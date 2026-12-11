package at.aimon.sandbox.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.AgentRuntimeId;
import at.aimon.core.agent.session.SessionId;
import at.aimon.core.base.Principal;
import at.aimon.core.environment.EnvironmentRequest;
import at.aimon.core.environment.ExecutionEnvironment;
import at.aimon.core.environment.ExecutionEnvironments;
import at.aimon.core.shell.ExecutionOptions;
import at.aimon.core.shell.ShellCommandResult;
import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.WorkspaceSandbox;
import at.aimon.sandbox.workspace.CreateWorkspace;
import at.aimon.sandbox.workspace.SandboxEvent;
import at.aimon.sandbox.workspace.SandboxSlot;
import at.aimon.sandbox.workspace.SandboxWorkspace;
import at.aimon.sandbox.workspace.SandboxWorkspaceId;
import at.aimon.sandbox.workspace.SandboxWorkspaceStore;
import at.aimon.sandbox.workspace.SessionOptionsStore;
import at.aimon.sandbox.workspace.SessionSandboxOptions;
import at.aimon.sandbox.workspace.SlotState;
import at.aimon.sandbox.workspace.WorkspaceState;

/**
 * Several nodes on one store (docs/design/workspace-sandbox-testing.md §4): {@value #NODES} {@link WorkspaceSandbox}
 * assemblies — each with its own node id, connection cache, node-local locks, scheduler and janitor — sharing the
 * host's workspace store, its session options store and one local provider, and racing on them from threads. It is
 * the multi-node half of a store's verification; {@link SandboxWorkspaceStoreContract} and
 * {@link SessionOptionsStoreContract} are the single-call half. A persistent store passes all three before it backs a
 * multi-node deployment.
 *
 * <pre>{@code
 * class JdbcMultiNodeTest extends MultiNodeStoreContract {
 *     protected SandboxWorkspaceStore createWorkspaceStore() { return new JdbcSandboxWorkspaceStore(freshSchema()); }
 *     protected SessionOptionsStore createSessionOptionsStore() { return new JdbcSessionOptionsStore(sameSchema()); }
 * }
 * }</pre>
 *
 * <p>
 * Each node gets the instances {@link #workspaceStoreForNode} and {@link #sessionOptionsStoreForNode} return —
 * by default the one shared instance; override them to give every node its own connection pool or client onto the same
 * database, which is closer to production. What it checks, per docs/design/workspace-sandbox-lifecycle.md §6.4:
 * concurrent connects share one sandbox; janitors on every node close an idle workspace once, confirm a lost sandbox
 * once and reclaim an orphan; a workspace one node creates is used through another; and a dead node's shell is taken
 * over (docs/design/workspace-sandbox-shell.md §3.4). Uses real processes and real time for the shell, so it runs where
 * {@link LocalProcessSandboxProvider} does.
 */
public abstract class MultiNodeStoreContract {

    /** How many nodes race. */
    protected static final int NODES = 3;

    private static final AgentRuntimeId RUNTIME = AgentRuntimeId.fromName("multi-node-contract");
    private static final Principal ALICE = Principal.user("alice");
    private static final Duration LOCK_HEARTBEAT = Duration.ofSeconds(1);
    private static final Duration LOST_CONFIRM_AFTER = Duration.ofSeconds(90);
    private static final Duration ORPHAN_GRACE = Duration.ofMinutes(10);

    private final ManualClock clock = new ManualClock();
    private final List<SandboxEvent> events = Collections.synchronizedList(new ArrayList<>());
    private final List<Node> nodes = new ArrayList<>();
    private LocalProcessSandboxProvider provider;
    private SandboxWorkspaceStore store;
    private SessionOptionsStore sessionOptions;
    private ExecutorService threads;

    /** @return a new, empty workspace store; called once per test */
    protected abstract SandboxWorkspaceStore createWorkspaceStore();

    /** @return a new, empty session options store; called once per test */
    protected abstract SessionOptionsStore createSessionOptionsStore();

    /**
     * @param shared
     *            what {@link #createWorkspaceStore()} returned for this test
     * @param node
     *            the node's index
     * @return the store the node uses: {@code shared}, or another client onto the same records
     */
    protected SandboxWorkspaceStore workspaceStoreForNode(SandboxWorkspaceStore shared, int node) {
        return shared;
    }

    /**
     * @param shared
     *            what {@link #createSessionOptionsStore()} returned for this test
     * @param node
     *            the node's index
     * @return the store the node uses: {@code shared}, or another client onto the same records
     */
    protected SessionOptionsStore sessionOptionsStoreForNode(SessionOptionsStore shared, int node) {
        return shared;
    }

    /**
     * Releases what {@link #createWorkspaceStore()} and {@link #createSessionOptionsStore()} opened (a connection pool,
     * a client) after every node is closed. Default: nothing.
     *
     * @param workspaces
     *            the test's workspace store
     * @param sessionOptions
     *            the test's session options store
     */
    protected void closeStores(SandboxWorkspaceStore workspaces, SessionOptionsStore sessionOptions) {
    }

    /** One node: an assembly with a scheduler of its own. */
    private static final class Node {
        private final WorkspaceSandbox sandbox;
        private final ManualScheduler scheduler;

        private Node(WorkspaceSandbox sandbox, ManualScheduler scheduler) {
            this.sandbox = sandbox;
            this.scheduler = scheduler;
        }
    }

    @BeforeEach
    void startNodes() {
        provider = LocalProcessSandboxProvider.builder().clock(clock).build();
        store = createWorkspaceStore();
        sessionOptions = createSessionOptionsStore();
        threads = Executors.newFixedThreadPool(NODES * 2);
        for (int i = 0; i < NODES; i++) {
            final ManualScheduler scheduler = new ManualScheduler(clock);
            final SandboxSettings settings = SandboxTestProfiles.settings(SandboxTestProfiles.local("standard").build())
                    .nodeId("node-" + i).activityWriteInterval(LOCK_HEARTBEAT).shellLockWait(Duration.ofSeconds(1))
                    .closeWait(Duration.ofSeconds(5)).maxRunningPerTenant(SandboxSettings.UNLIMITED)
                    // Explicit, because the scenarios below advance the clock past them.
                    .lostConfirmAfter(LOST_CONFIRM_AFTER).orphanGrace(ORPHAN_GRACE).closeAfter(Duration.ofHours(24))
                    .build();
            nodes.add(new Node(WorkspaceSandbox.builder().settings(settings).provider(provider)
                    .store(workspaceStoreForNode(store, i))
                    .sessionOptionsStore(sessionOptionsStoreForNode(sessionOptions, i))
                    .sessionOwnerLookup(session -> java.util.Optional.of(ALICE)).clock(clock).scheduler(scheduler)
                    .eventListener(events::add).build(), scheduler));
        }
    }

    @AfterEach
    void stopNodes() throws InterruptedException {
        threads.shutdownNow();
        try {
            for (Node node : nodes) {
                try {
                    node.sandbox.close();
                } catch (RuntimeException e) {
                    // The next node and the provider are still closed.
                }
            }
            nodes.clear();
            threads.awaitTermination(30, TimeUnit.SECONDS);
        } finally {
            try {
                provider.close();
            } finally {
                closeStores(store, sessionOptions);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // the scenarios
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void concurrentConnectsOfOneSessionShareOneSandbox() throws Exception {
        final SessionId session = SessionId.generate();

        final List<ShellCommandResult> results = onEveryNode(node -> bash(node, session, "echo ok"));

        assertThat(results).allSatisfy(result -> assertThat(result.stdout()).isEqualTo("ok\n"));
        assertThat(provider.sandboxCount()).isOne();
        assertThat(primary(session).generation()).isOne();
        assertThat(count(SandboxEvent.Type.PROVISIONED)).isOne();
    }

    @Test
    void aManagedWorkspaceCreatedOnOneNodeIsUsedThroughAnother() throws Exception {
        final SandboxWorkspaceId id = nodes.get(0).sandbox.workspaces().create(CreateWorkspace.named("shared"), ALICE)
                .id();
        final SessionId session = SessionId.generate();
        nodes.get(1).sandbox.workspaces().setSessionOptions(session, SessionSandboxOptions.Update.attach(id), ALICE);

        bash(nodes.get(2), session, "echo hello > /workspace/f");

        assertThat(bash(nodes.get(0), session, "cat /workspace/f").stdout()).isEqualTo("hello\n");
        assertThat(provider.sandboxCount()).isOne();
    }

    @Test
    void janitorsOnEveryNodeCloseAnIdleWorkspaceOnce() throws Exception {
        final SessionId session = SessionId.generate();
        bash(nodes.get(0), session, "true");

        clock.advance(Duration.ofHours(3));
        onEveryNode(this::janitorPass);
        assertThat(primary(session).state()).isEqualTo(SlotState.TERMINATED);
        clock.advance(Duration.ofHours(25));
        onEveryNode(this::janitorPass);

        assertThat(record(session).state()).isEqualTo(WorkspaceState.CLOSED);
        assertThat(count(SandboxEvent.Type.TERMINATED)).as("one CAS wins the termination").isOne();
        assertThat(count(SandboxEvent.Type.WORKSPACE_CLOSED)).as("one CAS wins the close").isOne();
        assertThat(provider.sandboxCount()).isZero();
    }

    @Test
    void janitorsOnEveryNodeConfirmALostSandboxOnce() throws Exception {
        final SessionId session = SessionId.generate();
        bash(nodes.get(0), session, "true");
        provider.destroy(primary(session).providerRef().orElseThrow());

        onEveryNode(this::janitorPass);
        assertThat(primary(session).missingSince()).isPresent();
        clock.advance(LOST_CONFIRM_AFTER.plusSeconds(1));
        onEveryNode(this::janitorPass);

        assertThat(primary(session).state()).isEqualTo(SlotState.TERMINATED);
        assertThat(primary(session).lostAt()).isPresent();
        assertThat(count(SandboxEvent.Type.LOST)).isOne();
        assertThat(bash(nodes.get(1), session, "echo back").stdout()).isEqualTo("back\n");
        assertThat(primary(session).generation()).isEqualTo(2);
    }

    @Test
    void janitorsOnEveryNodeReclaimAnOrphan() throws Exception {
        final SessionId session = SessionId.generate();
        bash(nodes.get(0), session, "true");
        final SandboxWorkspace lostRecord = record(session);
        store.delete(lostRecord.id(), lostRecord.version());

        onEveryNode(this::janitorPass);
        clock.advance(ORPHAN_GRACE.plusMinutes(1));
        onEveryNode(this::janitorPass);

        assertThat(provider.sandboxCount()).isZero();
    }

    @Test
    void aDeadNodesShellIsTakenOverByAnother() throws Exception {
        final SessionId session = SessionId.generate();
        bash(nodes.get(0), session, "true");
        final Path owner = provider.hostRoot(primary(session).providerRef().orElseThrow())
                .resolve("workspace/.aimon-shell/" + at.aimon.sandbox.binding.ShellKey.session(session).directoryName()
                        + "/owner");
        Files.deleteIfExists(owner);
        // Node 0's lock heartbeat runs on its manual scheduler, which nobody ticks: it is dead while its command runs.
        final Future<ShellCommandResult> held = threads.submit(() -> bash(nodes.get(0), session, "sleep 120"));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(owner) || Files.readString(owner).isBlank()) {
            assertThat(System.nanoTime()).as("node 0 holds the shell").isLessThan(deadline);
            Thread.sleep(50);
        }
        // Polled, not timed: node 0 counts as dead once its record is three heartbeat intervals old on the sandbox's
        // clock,
        // and a loaded machine or a coarse file timestamp must not turn that into a flaky failure. Until then the
        // answer is "in use by another node".
        ShellCommandResult taken = null;
        final long takeoverDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (taken == null) {
            try {
                taken = bash(nodes.get(1), session, "echo mine");
            } catch (Exception e) {
                assertThat(e).hasMessageContaining("in use by a command on another node");
                assertThat(System.nanoTime()).as("node 1 takes the shell over").isLessThan(takeoverDeadline);
                Thread.sleep(LOCK_HEARTBEAT.toMillis());
            }
        }

        assertThat(taken.stdout()).isEqualTo("mine\n");
        assertThat(taken.notices()).anySatisfy(notice -> assertThat(notice).contains("was terminated"));
        // The killed command ends one way or the other — an error or a result — but it ends.
        try {
            held.get(20, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            // Ended with an error: as good as a result. A TimeoutException fails the test.
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------------------------

    private interface NodeCall<T> {
        T call(Node node) throws Exception;
    }

    /** Runs {@code call} on every node at once, released together, and returns what each answered. */
    private <T> List<T> onEveryNode(NodeCall<T> call) throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<T>> futures = new ArrayList<>();
        for (Node node : nodes) {
            final Callable<T> task = () -> {
                start.await();
                return call.call(node);
            };
            futures.add(threads.submit(task));
        }
        start.countDown();
        final List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get(120, TimeUnit.SECONDS));
        }
        return results;
    }

    private Void janitorPass(Node node) {
        node.sandbox.janitor().runOnce();
        return null;
    }

    private static ShellCommandResult bash(Node node, SessionId session, String command) throws Exception {
        final ExecutionEnvironment environment = ExecutionEnvironments.resolveOrUnavailable(
                node.sandbox.environmentProvider(),
                EnvironmentRequest.builder().agentRuntimeId(RUNTIME).sessionId(session).principal(ALICE).build());
        return environment.shell().execute(() -> command,
                ExecutionOptions.builder().timeout(Duration.ofMinutes(3)).build());
    }

    private SandboxWorkspace record(SessionId session) {
        return store.find(SandboxWorkspaceId.of("ws:" + session.value())).orElseThrow();
    }

    private SandboxSlot primary(SessionId session) {
        return record(session).slot("primary").orElseThrow();
    }

    private long count(SandboxEvent.Type type) {
        synchronized (events) {
            return events.stream().filter(event -> event.type() == type).count();
        }
    }
}
