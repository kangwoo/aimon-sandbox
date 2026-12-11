package at.aimon.sandbox.workspace;

import static at.aimon.sandbox.SandboxHarness.ALICE;
import static at.aimon.sandbox.SandboxHarness.bash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.session.SessionId;
import at.aimon.core.environment.ExecutionEnvironment;
import at.aimon.sandbox.SandboxAdministration;
import at.aimon.sandbox.SandboxConfigurationException;
import at.aimon.sandbox.SandboxHarness;
import at.aimon.sandbox.profile.SharedAccess;
import at.aimon.sandbox.provider.SandboxLabels;
import at.aimon.sandbox.testkit.SandboxTestProfiles;

/**
 * The workspace volume (docs/design/workspace-sandbox-filesystem.md §8.5, lifecycle §6.3, §7): a persistent root or
 * {@code /shared} outlives the sandboxes of a workspace; a derived workspace's volume ends with its close, a managed
 * one's with its purge; the janitor reclaims what no record names.
 */
class WorkspaceVolumeTest {

    private SandboxHarness harness = SandboxHarness.builder().sharedVolumes()
            .profile(SandboxTestProfiles.local("standard").persistentRoot(true).build()).build();

    @AfterEach
    void close() {
        harness.close();
    }

    private List<SandboxEvent> events(SandboxEvent.Type type) {
        return harness.events.stream().filter(e -> e.type() == type).toList();
    }

    private void terminate(SandboxWorkspaceId id) {
        SandboxAdministration.of(harness.sandbox).terminateSlot(id, "primary",
                at.aimon.core.base.Principal.service("ops", "ops"));
    }

    @Test
    @DisplayName("a persistent root keeps the working tree across sandboxes; the rest of /workspace starts empty")
    void aPersistentRootOutlivesItsSandboxes() throws Exception {
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "echo kept > /workspace/repo/f && echo gone > /workspace/other");
        final SandboxWorkspace record = harness.record(session);
        assertThat(record.sharedVolume()).hasValueSatisfying(volume -> assertThat(volume.name())
                .startsWith(SandboxLabels.volumePrefix("test")).endsWith(record.incarnation()));

        terminate(record.id());
        final ExecutionEnvironment next = harness.mainTurn(session, ALICE);

        assertThat(bash(next, "cat /workspace/repo/f; ls /workspace/other 2>&1 || true").stdout()).contains("kept")
                .contains("No such file");
        assertThat(harness.primary(session).generation()).isEqualTo(2);
        assertThat(next.drainNotices()).singleElement().asString().contains("were kept on the workspace volume");
        assertThat(bash(next, "pwd").stdout()).as("the root is still the root").isEqualTo("/workspace/repo\n");
    }

    @Test
    @DisplayName("shared-access mounts the volume at /shared; the root is the sandbox's own")
    void sharedAccessMountsSlashShared() throws Exception {
        harness.close();
        harness = SandboxHarness.builder().sharedVolumes()
                .profile(SandboxTestProfiles.local("standard").sharedAccess(SharedAccess.RW).build()).build();
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "echo plan > /shared/plan.md && echo tree > /workspace/repo/f");

        terminate(harness.record(session).id());

        assertThat(bash(harness.mainTurn(session, ALICE), "cat /shared/plan.md; ls /workspace/repo").stdout())
                .isEqualTo("plan\n");
    }

    @Test
    @DisplayName("a derived workspace's volume is deleted at close; the idle reopen gets a new, empty one")
    void aDerivedVolumeEndsWithItsIncarnation() throws Exception {
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "echo old > /workspace/repo/f");
        final String volume = harness.record(session).sharedVolume().orElseThrow().name();

        harness.clock.advance(Duration.ofHours(3));
        harness.sandbox.janitor().runOnce();
        harness.clock.advance(Duration.ofHours(25));
        harness.sandbox.janitor().runOnce();

        assertThat(harness.record(session).state()).isEqualTo(WorkspaceState.CLOSED);
        assertThat(harness.record(session).sharedVolume()).isEmpty();
        assertThat(events(SandboxEvent.Type.VOLUME_DELETED)).singleElement()
                .satisfies(e -> assertThat(e.cause()).contains(volume));
        assertThat(Files.exists(harness.local.volumeHostPath(volume))).isFalse();
        final ExecutionEnvironment reopened = harness.mainTurn(session, ALICE);
        assertThat(bash(reopened, "ls /workspace/repo").stdout()).isEmpty();
        assertThat(harness.record(session).sharedVolume().orElseThrow().name()).isNotEqualTo(volume);
        assertThat(reopened.drainNotices()).contains(SandboxWorkspaceManager.RESET_NOTICE);
    }

    @Test
    @DisplayName("a managed workspace keeps its volume through close and reopen; purge deletes it")
    void aManagedVolumeEndsWithItsPurge() throws Exception {
        final SandboxWorkspaceId id = harness.sandbox.workspaces()
                .create(at.aimon.sandbox.workspace.CreateWorkspace.named("ou sandbox"), ALICE).id();
        final SessionId session = SessionId.generate();
        final java.util.Map<String, String> attached = java.util.Map.of("sandbox.workspace", id.value());
        bash(harness.mainTurn(session, ALICE, attached),
                "git init -q /workspace/repo && echo work > /workspace/repo/f");
        final String volume = harness.store.find(id).orElseThrow().sharedVolume().orElseThrow().name();

        harness.sandbox.workspaces().close(id, ALICE);
        assertThat(harness.store.find(id).orElseThrow().sharedVolume()).map(v -> v.name()).contains(volume);
        assertThat(events(SandboxEvent.Type.VOLUME_DELETED)).isEmpty();
        assertThat(harness.sandbox.workspaces().reopen(id, ALICE).volume()).contains(volume);
        assertThat(bash(harness.mainTurn(session, ALICE, attached), "cat /workspace/repo/f; ls -a /workspace/repo")
                .stdout()).contains("work").contains(".git");

        harness.sandbox.workspaces().close(id, ALICE);
        harness.sandbox.workspaces().purge(id, ALICE);

        assertThat(events(SandboxEvent.Type.VOLUME_DELETED)).singleElement()
                .satisfies(e -> assertThat(e.cause()).startsWith("purge").contains(volume));
        assertThat(Files.exists(harness.local.volumeHostPath(volume))).isFalse();
    }

    @Test
    @DisplayName("the janitor deletes a volume no record names, after the orphan grace; it leaves the rest alone")
    void theJanitorReclaimsUnnamedVolumes() throws Exception {
        final SessionId session = SessionId.generate();
        bash(harness.mainTurn(session, ALICE), "true");
        final String named = harness.record(session).sharedVolume().orElseThrow().name();
        final Path orphan = harness.local
                .volumeHostPath(SandboxLabels.volumePrefix("test") + "left-by-a-failed-create");
        final Path foreign = harness.local.volumeHostPath(SandboxLabels.volumePrefix("other") + "not-ours");
        Files.createDirectories(orphan);
        Files.createDirectories(foreign);

        harness.sandbox.janitor().runOnce();
        assertThat(Files.exists(orphan)).as("not before the grace").isTrue();
        harness.clock.advance(Duration.ofMinutes(11));
        harness.sandbox.janitor().runOnce();

        assertThat(Files.exists(orphan)).isFalse();
        assertThat(Files.exists(foreign)).as("another deployment's").isTrue();
        assertThat(Files.exists(harness.local.volumeHostPath(named))).as("named and mounted").isTrue();
    }

    @Test
    @DisplayName("startup refuses a persistent root with shared-access, and a volume the provider cannot delete")
    void startupChecks() {
        harness.close();
        assertThatThrownBy(() -> SandboxHarness.builder().sharedVolumes()
                .profile(SandboxTestProfiles.local("p").persistentRoot(true).sharedAccess(SharedAccess.RO).build())
                .build()).isInstanceOf(SandboxConfigurationException.class).hasMessageContaining("mounted once");
        assertThatThrownBy(() -> SandboxHarness.builder()
                .profile(SandboxTestProfiles.local("p").persistentRoot(true).build()).build())
                .isInstanceOf(SandboxConfigurationException.class).hasMessageContaining("SHARED_VOLUME");
        harness = SandboxHarness.standard();
    }

    @Test
    @DisplayName("only the primary slot mounts the workspace volume: another slot's sandbox is refused, never shared")
    void anotherSlotNeverMountsTheVolume() throws Exception {
        final SessionId session = SessionId.generate();
        final ExecutionEnvironment parent = harness.mainTurn(session, ALICE);
        bash(parent, "echo mine > /workspace/repo/f");

        final ExecutionEnvironment review = harness.fork(parent, at.aimon.core.agent.ExecutionId.generate(), ALICE,
                java.util.Map.of("sandbox.slot", "review"));

        assertThatThrownBy(() -> bash(review, "true")).hasMessageContaining("only the primary slot");
        assertThat(harness.local.sandboxCount()).isOne();
    }

    @Test
    @DisplayName("a managed workspace reopened after an idle close hears that its volume's files were kept")
    void anIdleReopenOfAManagedWorkspaceSaysWhatWasKept() throws Exception {
        final SandboxWorkspaceId id = harness.sandbox.workspaces()
                .create(at.aimon.sandbox.workspace.CreateWorkspace.named("ou sandbox"), ALICE).id();
        final java.util.Map<String, String> attached = java.util.Map.of("sandbox.workspace", id.value());
        bash(harness.mainTurn(SessionId.generate(), ALICE, attached), "echo kept > /workspace/repo/f");
        harness.clock.advance(Duration.ofHours(3));
        harness.sandbox.janitor().runOnce();
        harness.clock.advance(Duration.ofHours(25));
        harness.sandbox.janitor().runOnce();
        assertThat(harness.store.find(id).orElseThrow().state()).isEqualTo(WorkspaceState.CLOSED);

        final ExecutionEnvironment back = harness.mainTurn(SessionId.generate(), ALICE, attached);

        assertThat(bash(back, "cat /workspace/repo/f").stdout()).isEqualTo("kept\n");
        assertThat(back.drainNotices()).contains(SandboxWorkspaceManager.RESET_KEPT_NOTICE)
                .doesNotContain(SandboxWorkspaceManager.RESET_NOTICE);
    }
}
