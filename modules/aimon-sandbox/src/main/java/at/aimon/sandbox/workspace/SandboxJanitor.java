package at.aimon.sandbox.workspace;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import at.aimon.core.agent.session.SessionId;
import at.aimon.core.agent.session.store.SessionRecordStore;
import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.profile.SandboxProfile;

/**
 * The application-scoped loop that enforces idle policy and reconciles sandboxes
 * (docs/design/workspace-sandbox-lifecycle.md §6.1, §6.2). One {@link #runOnce()} does, in order:
 *
 * <ol>
 * <li><b>terminate</b> — every RUNNING slot idle for its profile's {@code terminateAfter} (the longest configured
 * value when its profile was removed);</li>
 * <li><b>reclaim</b> — every PROVISIONING slot whose claim is older than twice {@code provisionTimeout}: its claimer is
 * gone, and nobody connected to take it over (§2.4). It becomes TERMINATED, so it no longer blocks the idle close or
 * holds an admission slot;</li>
 * <li><b>idle close</b> — every OPEN workspace with no live slot for {@code closeAfter}, counted from the latest of
 * its creation, its last reopen and its slots' {@code lastActiveAt};</li>
 * <li><b>resume</b> — every close stuck in CLOSING for {@code closeResumeAfter}, from the top;</li>
 * <li><b>tombstones</b> — every {@code DERIVED} CLOSED record older than {@code closedRetention} is deleted, and one
 * closed because its session was deleted ({@link CloseCause#SESSION_DELETED}) on the first pass; a {@code MANAGED} one
 * is kept until {@code purge} (§7.3);</li>
 * <li><b>options sweep</b> — session options still attached to a workspace whose record is gone (a {@code purge}
 * whose own {@code deleteByWorkspace} failed) are cleared;</li>
 * <li><b>deleted sessions</b> — when core's session store is wired, the options of a session that no longer exists are
 * deleted once they are older than {@code closedRetention}: the deletion event was lost, or the session was deleted
 * outside the router (§7.4);</li>
 * <li>node-local: {@code exec:} shell directories unused for {@code execShellIdle};</li>
 * <li><b>reconcile</b> — the deployment's sandboxes against the records: orphans, stale generations, failed leftovers
 * and duplicates are destroyed, missing sandboxes confirmed LOST ({@link SandboxReconciler}).</li>
 * </ol>
 *
 * Every transition re-checks its condition on a freshly read record inside the CAS — a heartbeat that pushed
 * {@code lastActivityAt} in the meantime wins — and calls the provider only after the CAS. One workspace failing is
 * logged and the loop goes on. Volume reconciliation (§6.3) arrives with implementation step 5.
 */
public final class SandboxJanitor implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SandboxJanitor.class);
    private static final int SWEEP_PAGE = 100;

    private final SandboxWorkspaceManager manager;
    private final SandboxScheduler scheduler;
    private final SandboxSettings settings;
    private final SandboxReconciler reconciler;
    private final VolumeReconciler volumes;
    private final Gate gate;
    private SandboxScheduler.Cancellable task;

    /**
     * Whether this node's scheduled pass runs now (docs/design/workspace-sandbox-lifecycle.md §6.4). Janitors on every
     * node are safe — that is the default and needs no gate. A host that wants one janitor anyway (to save the
     * duplicate provider listings of a large deployment) answers from its own leader election or scheduler lock.
     * Asked before every scheduled pass, never by {@link #runOnce()}; a gate that throws skips the pass.
     */
    @FunctionalInterface
    public interface Gate {
        /** Every pass runs. */
        Gate ALWAYS = () -> true;

        /** @return whether this node runs the pass now */
        boolean mayRun();
    }

    /**
     * <p>
     * <b>Internal.</b> Public only for use across this library's packages: not supported API, and it may change in
     * any release.
     *
     * @param manager
     *            the manager whose close path this uses
     * @param scheduler
     *            runs the loop every {@code janitor.interval} once {@linkplain #start() started}
     */
    public SandboxJanitor(SandboxWorkspaceManager manager, SandboxScheduler scheduler) {
        this(manager, scheduler, Gate.ALWAYS);
    }

    /**
     * <p>
     * <b>Internal.</b> Public only for use across this library's packages: not supported API, and it may change in
     * any release.
     *
     * @param manager
     *            the manager whose close path this uses
     * @param scheduler
     *            runs the loop every {@code janitor.interval} once {@linkplain #start() started}
     * @param gate
     *            asked before every scheduled pass
     */
    public SandboxJanitor(SandboxWorkspaceManager manager, SandboxScheduler scheduler, Gate gate) {
        this.manager = Objects.requireNonNull(manager, "manager must not be null");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
        this.gate = Objects.requireNonNull(gate, "gate must not be null");
        this.settings = manager.settings();
        this.reconciler = new SandboxReconciler(manager);
        this.volumes = new VolumeReconciler(manager);
    }

    /**
     * Schedules {@link #runOnce()} every {@code janitor.interval}. Idempotent.
     *
     * @return this janitor
     */
    public synchronized SandboxJanitor start() {
        if (task == null) {
            task = scheduler.scheduleAtFixedRate(this::scheduledPass, settings.janitorInterval());
        }
        return this;
    }

    private void scheduledPass() {
        final boolean run;
        try {
            run = gate.mayRun();
        } catch (RuntimeException e) {
            log.warn("The janitor gate failed; this pass is skipped: {}", e.getMessage(), e);
            return;
        }
        if (run) {
            runOnce();
        }
    }

    /** One pass over every item; safe to call directly (tests do), and on several nodes at once. */
    public void runOnce() {
        final Instant now = manager.clock().instant();
        forEach(Set.of(WorkspaceState.OPEN), workspace -> enforceIdle(workspace, now));
        forEach(Set.of(WorkspaceState.CLOSING), workspace -> resumeClose(workspace, now));
        forEach(Set.of(WorkspaceState.CLOSED), workspace -> deleteTombstone(workspace, now));
        sweepSessionOptions();
        sweepDeletedSessions(now);
        try {
            manager.connections().sweepExecShells(settings.execShellIdle());
        } catch (RuntimeException e) {
            log.warn("Sweeping exec shell directories failed: {}", e.getMessage(), e);
        }
        reconciler.reconcile(manager.clock().instant());
        try {
            volumes.reconcile(manager.clock().instant());
        } catch (RuntimeException e) {
            log.warn("Volume reconciliation failed: {}", e.getMessage(), e);
        }
    }

    private void forEach(Set<WorkspaceState> states, Consumer<SandboxWorkspace> action) {
        WorkspaceScan scan = WorkspaceScan.builder().states(states).build();
        while (true) {
            final List<SandboxWorkspace> page;
            try {
                page = manager.store().scan(scan);
            } catch (RuntimeException e) {
                log.warn("Janitor scan of {} workspaces failed: {}", states, e.getMessage(), e);
                return;
            }
            for (SandboxWorkspace workspace : page) {
                try {
                    action.accept(workspace);
                } catch (RuntimeException e) {
                    log.warn("Janitor failed on workspace {}; the next cycle retries: {}", workspace.id(),
                            e.getMessage(), e);
                }
            }
            if (page.size() < scan.limit()) {
                return;
            }
            scan = scan.next(page.get(page.size() - 1).id());
        }
    }

    private void enforceIdle(SandboxWorkspace workspace, Instant now) {
        for (SandboxSlot slot : workspace.slots().values()) {
            if (slot.state() == SlotState.PROVISIONING
                    && slot.provisioning().map(claim -> manager.provisioningAbandoned(claim, now)).orElse(false)) {
                manager.reclaimProvisioning(workspace.id(), slot);
                continue;
            }
            if (slot.state() != SlotState.RUNNING) {
                continue;
            }
            final Duration terminateAfter = terminateAfter(slot);
            if (idleFor(slot.lastActivityAt(), now, terminateAfter)) {
                manager.terminateSlot(workspace.id(), slot.name(), "idle for " + terminateAfter,
                        current -> current.state() == SlotState.RUNNING && current.generation() == slot.generation()
                                && idleFor(current.lastActivityAt(), manager.clock().instant(), terminateAfter));
            }
        }
        manager.store().find(workspace.id()).filter(current -> idleClosable(current, now))
                .ifPresent(current -> manager.closeProcedure(current.id(), CloseCause.IDLE,
                        fresh -> idleClosable(fresh, manager.clock().instant())));
    }

    /** A removed profile's slot gets the longest configured {@code terminateAfter}: never earlier than any live one. */
    private Duration terminateAfter(SandboxSlot slot) {
        return manager.profiles().find(slot.profile()).flatMap(SandboxProfile::terminateAfter)
                .or(() -> manager.profiles().longestTerminateAfter()).orElse(Duration.ofDays(365));
    }

    private boolean idleClosable(SandboxWorkspace workspace, Instant now) {
        if (workspace.state() != WorkspaceState.OPEN
                || workspace.slots().values().stream().anyMatch(SandboxSlot::live)) {
            return false;
        }
        Instant lastUse = workspace.createdAt();
        final Optional<Instant> opened = workspace.stateSince();
        if (opened.isPresent() && opened.get().isAfter(lastUse)) {
            lastUse = opened.get();
        }
        for (SandboxSlot slot : workspace.slots().values()) {
            final Optional<Instant> active = slot.lastActiveAt();
            if (active.isPresent() && active.get().isAfter(lastUse)) {
                lastUse = active.get();
            }
        }
        return idleFor(lastUse, now, settings.closeAfter());
    }

    private void resumeClose(SandboxWorkspace workspace, Instant now) {
        if (workspace.stateSince().map(since -> idleFor(since, now, settings.closeResumeAfter())).orElse(true)) {
            log.info("Resuming the close of workspace {}, stuck in CLOSING since {}", workspace.id(),
                    workspace.stateSince().orElse(null));
            // Only the close this pass scanned: one finished and reopened since (another closer, an idle auto-reopen)
            // is a live workspace, and a later close of it is its own closer's to finish.
            manager.closeProcedure(workspace.id(), workspace.closeCause().orElse(CloseCause.EXPLICIT),
                    current -> current.state() == WorkspaceState.CLOSING
                            && current.incarnation().equals(workspace.incarnation()));
        }
    }

    private void deleteTombstone(SandboxWorkspace workspace, Instant now) {
        if (workspace.origin() == WorkspaceOrigin.MANAGED) {
            // Its id may be named by session options and agent definitions; only purge ends it (§7.3).
            return;
        }
        if (workspace.closeCause().orElse(null) == CloseCause.SESSION_DELETED) {
            // No later turn of a deleted session needs the tombstone, and a new session with the same id waits for it.
            manager.finishSessionDeletion(workspace.id(), workspace.incarnation());
            return;
        }
        if (workspace.stateSince().map(since -> idleFor(since, now, settings.closedRetention())).orElse(true)) {
            try {
                manager.store().delete(workspace.id(), workspace.version());
                log.debug("Deleted the expired CLOSED record of workspace {}", workspace.id());
            } catch (StaleVersionException e) {
                log.debug("Workspace {} changed since the scan; its record is kept", workspace.id());
            }
        }
    }

    /**
     * Clears the attachment of options whose workspace record no longer exists. Ids in options are managed ids, which
     * are never reused, so a missing record is a purged one and nothing can re-create it in between.
     */
    private void sweepSessionOptions() {
        final SessionOptionsStore options = manager.sessionOptionsStore();
        Optional<SandboxWorkspaceId> after = Optional.empty();
        try {
            while (true) {
                final Page<SandboxWorkspaceId, SandboxWorkspaceId> page = options.workspaces(after, SWEEP_PAGE);
                for (SandboxWorkspaceId id : page.items()) {
                    if (manager.store().find(id).isEmpty()) {
                        final int cleared = options.deleteByWorkspace(id);
                        log.info("Cleared the attachment of {} session(s) to purged workspace {}", cleared, id);
                    }
                }
                if (page.next().isEmpty()) {
                    return;
                }
                after = page.next();
            }
        } catch (RuntimeException e) {
            log.warn("Sweeping the session options of purged workspaces failed; the next cycle retries: {}",
                    e.getMessage(), e);
        }
    }

    /**
     * Deletes the options of sessions core's store no longer has. The grace of {@code closedRetention} keeps a record
     * written before its session's first submit, which a host lookup can allow. Nothing to do without the store.
     */
    private void sweepDeletedSessions(Instant now) {
        final Optional<SessionRecordStore> records = manager.sessionRecords();
        if (records.isEmpty()) {
            return;
        }
        final SessionOptionsStore options = manager.sessionOptionsStore();
        Optional<SessionId> after = Optional.empty();
        try {
            while (true) {
                final Page<SessionSandboxOptions, SessionId> page = options.sessions(after, SWEEP_PAGE);
                for (SessionSandboxOptions record : page.items()) {
                    if (idleFor(record.updatedAt(), now, settings.closedRetention())
                            && !records.get().exists(record.session())) {
                        deleteOptions(options, record);
                    }
                }
                if (page.next().isEmpty()) {
                    return;
                }
                after = page.next();
            }
        } catch (RuntimeException e) {
            log.warn("Sweeping the options of deleted sessions failed; the next cycle retries: {}", e.getMessage(), e);
        }
    }

    private static void deleteOptions(SessionOptionsStore options, SessionSandboxOptions record) {
        try {
            options.delete(record.session(), record.version());
            log.info("Deleted the sandbox options of session {}, which no longer exists", record.session().value());
        } catch (StaleVersionException e) {
            log.debug("The options of session {} changed since the scan; they are kept", record.session().value());
        }
    }

    private static boolean idleFor(Instant since, Instant now, Duration limit) {
        return Duration.between(since, now).compareTo(limit) >= 0;
    }

    /** Stops the scheduled loop. */
    @Override
    public synchronized void close() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }
}
