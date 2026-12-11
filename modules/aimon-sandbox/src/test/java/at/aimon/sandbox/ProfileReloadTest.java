package at.aimon.sandbox;

import static at.aimon.sandbox.SandboxHarness.ALICE;
import static at.aimon.sandbox.SandboxHarness.bash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.session.SessionId;
import at.aimon.sandbox.testkit.SandboxTestProfiles;
import at.aimon.sandbox.workspace.CreateWorkspace;
import at.aimon.sandbox.workspace.SandboxWorkspaceId;

/** {@link WorkspaceSandbox#reloadProfiles} (docs/design/workspace-sandbox-configuration.md §3.3). */
class ProfileReloadTest {

    private final SandboxHarness harness = SandboxHarness.builder()
            .profile(SandboxTestProfiles.local("standard").build()).build();

    @AfterEach
    void close() {
        harness.close();
    }

    @Test
    @DisplayName("a reloaded set is used at once: a new profile can be asked for, the new default applies")
    void theNewSetAppliesAtOnce() throws Exception {
        harness.sandbox.reloadProfiles(
                List.of(SandboxTestProfiles.local("standard").build(), SandboxTestProfiles.local("big").build()),
                "big");

        final SandboxWorkspaceId big = harness.sandbox.workspaces()
                .create(CreateWorkspace.builder().name("big").profile("big").build(), ALICE).id();
        assertThat(harness.store.find(big).orElseThrow().slot("primary").orElseThrow().profile()).isEqualTo("big");
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "true");
        assertThat(harness.primary(session).profile()).as("the new default").isEqualTo("big");
        assertThat(harness.sandbox.settings().defaultProfile()).isEqualTo("big");
        assertThat(harness.sandbox.profiles().all()).containsOnlyKeys("standard", "big");
    }

    @Test
    @DisplayName("a running slot keeps its sandbox; one whose profile was removed answers 'no longer configured'")
    void runningSlotsKeepTheirSandbox() throws Exception {
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "echo kept > /workspace/f");

        harness.sandbox.reloadProfiles(List.of(SandboxTestProfiles.local("other").build()), "other");

        assertThatThrownBy(() -> bash(harness.mainTurn(session, ALICE), "cat /workspace/f"))
                .hasMessageContaining("no longer configured");
        harness.sandbox.reloadProfiles(List.of(SandboxTestProfiles.local("standard").build()), "standard");
        assertThat(bash(harness.mainTurn(session, ALICE), "cat /workspace/f").stdout()).as("same sandbox")
                .contains("kept");
    }

    @Test
    @DisplayName("a set that fails a startup check is refused whole, and the old set stays")
    void anInvalidSetIsRefused() {
        assertThatThrownBy(
                () -> harness.sandbox.reloadProfiles(List.of(SandboxTestProfiles.local("a").build()), "missing"))
                .isInstanceOf(SandboxConfigurationException.class).hasMessageContaining("default-profile 'missing'");
        assertThatThrownBy(() -> harness.sandbox
                .reloadProfiles(List.of(SandboxTestProfiles.local("a").pauseAfter(Duration.ofMinutes(5)).build()), "a"))
                .isInstanceOf(SandboxConfigurationException.class);

        assertThat(harness.sandbox.profiles().all()).containsOnlyKeys("standard");
        assertThat(harness.sandbox.profiles().defaultProfileName()).isEqualTo("standard");
    }

    @Test
    @DisplayName("a create repeated after the default profile changed still finds its workspace")
    void aRepeatedCreateSurvivesADefaultChange() {
        final CreateWorkspace request = CreateWorkspace.builder().name("row").externalRef("row-1").build();
        final SandboxWorkspaceId first = harness.sandbox.workspaces().create(request, ALICE).id();

        harness.sandbox.reloadProfiles(
                List.of(SandboxTestProfiles.local("standard").build(), SandboxTestProfiles.local("big").build()),
                "big");

        assertThat(harness.sandbox.workspaces().create(request, ALICE).id()).isEqualTo(first);
    }
}
