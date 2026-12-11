package at.aimon.sandbox.workspace;

import static at.aimon.sandbox.SandboxHarness.ALICE;
import static at.aimon.sandbox.SandboxHarness.bash;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.session.SessionId;
import at.aimon.sandbox.SandboxHarness;
import at.aimon.sandbox.testkit.ManualScheduler;

/** {@link SandboxJanitor.Gate}: a scheduled pass runs only while the gate says so (lifecycle §6.4). */
class JanitorGateTest {

    private final SandboxHarness harness = SandboxHarness.standard();

    @AfterEach
    void close() {
        harness.close();
    }

    @Test
    @DisplayName("a closed gate skips the scheduled pass; an open one runs it; a throwing one skips it")
    void theGateDecidesEachScheduledPass() throws Exception {
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "true");
        final AtomicBoolean leader = new AtomicBoolean(false);
        final AtomicBoolean broken = new AtomicBoolean(false);
        final ManualScheduler scheduler = new ManualScheduler(harness.clock);
        final SandboxJanitor janitor = new SandboxJanitor(harness.sandbox.manager(), scheduler, () -> {
            if (broken.get()) {
                throw new IllegalStateException("lock service down");
            }
            return leader.get();
        }).start();

        harness.clock.advance(Duration.ofHours(3));
        scheduler.advance(Duration.ofMinutes(1));
        assertThat(harness.primary(session).state()).as("not the leader").isEqualTo(SlotState.RUNNING);

        broken.set(true);
        scheduler.advance(Duration.ofMinutes(1));
        assertThat(harness.primary(session).state()).isEqualTo(SlotState.RUNNING);

        broken.set(false);
        leader.set(true);
        scheduler.advance(Duration.ofMinutes(1));
        assertThat(harness.primary(session).state()).isEqualTo(SlotState.TERMINATED);
        janitor.close();
    }
}
