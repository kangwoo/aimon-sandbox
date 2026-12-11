package at.aimon.sandbox.workspace;

import static at.aimon.sandbox.SandboxHarness.ALICE;
import static at.aimon.sandbox.SandboxHarness.bash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.session.SessionId;
import at.aimon.core.shell.ExecutionOptions;
import at.aimon.core.shell.ShellCommandResult;
import at.aimon.sandbox.SandboxHarness;

/**
 * Taking a shell over from a dead node (docs/design/workspace-sandbox-shell.md §3.4), on two nodes in one JVM sharing
 * one store and one local provider. Node A's lock heartbeat runs on its manual scheduler, so A "dies" by never being
 * ticked while its command keeps the lock in the sandbox — what a crashed JVM leaves behind. Ages are the sandbox's own
 * (real) clock: the lock heartbeat interval is one second here, so a holder is dead after three.
 */
class ShellLockTakeoverTest {

    private static final Duration INTERVAL = Duration.ofSeconds(1);

    private final SandboxHarness nodeA = SandboxHarness.builder()
            .settings(s -> s.nodeId("node-a").activityWriteInterval(INTERVAL).shellLockWait(Duration.ofSeconds(1)))
            .build();
    private final SandboxHarness nodeB = SandboxHarness.builder().store(nodeA.store).local(nodeA.local)
            .settings(s -> s.nodeId("node-b").activityWriteInterval(INTERVAL).shellLockWait(Duration.ofSeconds(1)))
            .build();

    @AfterEach
    void close() {
        nodeB.sandbox.close();
        nodeA.close();
    }

    /** Starts a long foreground command on node A and waits until it holds the shell. */
    private CompletableFuture<ShellCommandResult> holdOnA(SessionId session) throws Exception {
        bash(nodeA.mainTurn(session, ALICE), "true");
        final Path owner = nodeA.host(session, "/workspace/.aimon-shell/"
                + at.aimon.sandbox.binding.ShellKey.session(session).directoryName() + "/owner");
        Files.deleteIfExists(owner);
        final CompletableFuture<ShellCommandResult> held = CompletableFuture.supplyAsync(() -> {
            try {
                return bash(nodeA.mainTurn(session, ALICE), "sleep 120",
                        ExecutionOptions.builder().timeout(Duration.ofMinutes(3)).build());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(owner) || Files.readString(owner).isBlank()) {
            assertThat(System.nanoTime()).as("node A holds the shell").isLessThan(deadline);
            Thread.sleep(50);
        }
        assertThat(Files.readString(owner)).startsWith("node-a ");
        return held;
    }

    @Test
    @DisplayName("a holder whose node keeps its heartbeat is left alone: 'in use by another node'")
    void aLiveHolderIsNotTakenOver() throws Exception {
        final SessionId session = SessionId.generate();
        final CompletableFuture<ShellCommandResult> held = holdOnA(session);

        assertThatThrownBy(() -> bash(nodeB.mainTurn(session, ALICE), "echo b"))
                .hasMessageContaining("in use by a command on another node").hasMessageContaining("node-a");
        assertThat(held).isNotDone();
    }

    @Test
    @DisplayName("a holder whose node let its heartbeat go stale is killed; the command runs and says so")
    void aDeadHoldersShellIsTakenOver() throws Exception {
        final SessionId session = SessionId.generate();
        final CompletableFuture<ShellCommandResult> held = holdOnA(session);
        Thread.sleep(INTERVAL.multipliedBy(4).toMillis());

        final ShellCommandResult onB = bash(nodeB.mainTurn(session, ALICE), "echo b");

        assertThat(onB.stdout()).isEqualTo("b\n");
        assertThat(onB.notices()).anySatisfy(notice -> assertThat(notice).contains("was terminated"));
        assertThat(held).failsWithin(Duration.ofSeconds(20));
        assertThat(bash(nodeB.mainTurn(session, ALICE), "echo again").notices()).as("only the one that took over")
                .noneSatisfy(notice -> assertThat(notice).contains("was terminated"));
    }

    @Test
    @DisplayName("the holder's node writing its lock heartbeat keeps the shell its own past the stale age")
    void aFreshHeartbeatKeepsTheShell() throws Exception {
        final SessionId session = SessionId.generate();
        final CompletableFuture<ShellCommandResult> held = holdOnA(session);
        for (int i = 0; i < 4; i++) {
            Thread.sleep(INTERVAL.toMillis());
            nodeA.scheduler.advance(INTERVAL);
        }

        assertThatThrownBy(() -> bash(nodeB.mainTurn(session, ALICE), "echo b"))
                .hasMessageContaining("in use by a command on another node");
        assertThat(held).isNotDone();
    }
}
