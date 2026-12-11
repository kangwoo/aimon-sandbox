package at.aimon.sandbox.testkit;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import at.aimon.core.agent.session.SessionId;
import at.aimon.core.base.Principal;
import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.binding.UnattachedRule;
import at.aimon.sandbox.provider.ProviderSandboxRef;
import at.aimon.sandbox.provider.VolumeRef;
import at.aimon.sandbox.workspace.CloseCause;
import at.aimon.sandbox.workspace.ProvisioningClaim;
import at.aimon.sandbox.workspace.RetainedVolume;
import at.aimon.sandbox.workspace.SandboxSlot;
import at.aimon.sandbox.workspace.SandboxWorkspace;
import at.aimon.sandbox.workspace.SandboxWorkspaceId;
import at.aimon.sandbox.workspace.SessionSandboxOptions;
import at.aimon.sandbox.workspace.SlotFailure;
import at.aimon.sandbox.workspace.SlotState;
import at.aimon.sandbox.workspace.TenantId;
import at.aimon.sandbox.workspace.UnannouncedReset;
import at.aimon.sandbox.workspace.WorkspaceOrigin;
import at.aimon.sandbox.workspace.WorkspaceOwner;
import at.aimon.sandbox.workspace.WorkspaceQuota;
import at.aimon.sandbox.workspace.WorkspaceState;

/**
 * Store records with <b>every</b> field set to a value other than its default — the input of the "every field round
 * trips" checks of both store contracts (docs/design/workspace-sandbox-testing.md §1.2). A store that forgets a field,
 * today's or one a later release adds here, fails them. Instants carry whole milliseconds, the precision a store must
 * keep at least.
 */
public final class SandboxTestRecords {

    private static final Instant T = Instant.parse("2026-03-04T05:06:07.891Z");

    private SandboxTestRecords() {
    }

    /**
     * @param id
     *            the workspace id
     * @return a CLOSED managed record with every optional field present and two slots, one of them failed
     */
    public static SandboxWorkspace everyField(String id) {
        final SandboxSlot running = SandboxSlot.builder().name("primary").profile("standard").profileHash("hash-1")
                .state(SlotState.RUNNING).generation(7).providerRef(ProviderSandboxRef.of("test", "sandbox-7"))
                .seeded(true).missingSince(T.plusSeconds(1)).lastActivityAt(T.plusSeconds(2))
                .lastActiveAt(T.plusSeconds(3)).lostAt(T.plusSeconds(4)).build();
        final SandboxSlot failed = SandboxSlot.builder().name("worker").profile("large").profileHash("hash-2")
                .state(SlotState.FAILED).generation(3).provisioning(ProvisioningClaim.of(T.plusSeconds(5), "node-b"))
                .failure(SlotFailure.builder().at(T.plusSeconds(6)).kind(SlotFailure.Kind.PERMANENT).step("labels")
                        .reason("the labels did not match").attempts(4).profileHash("hash-old").build())
                .lastActivityAt(T.plusSeconds(7)).build();
        return SandboxWorkspace.builder().id(SandboxWorkspaceId.of(id))
                .owner(WorkspaceOwner.of(TenantId.of("tenant-x"), Principal.group("ou-7", "OU 7")))
                .origin(WorkspaceOrigin.MANAGED).name("every field").profile("standard")
                .access(SandboxSettings.WorkspaceAccess.TENANT).externalRef("host-row-42").state(WorkspaceState.CLOSED)
                .incarnation("zyxw9876").sharedVolume(VolumeRef.of("vol-shared")).stateSince(T.plusSeconds(8))
                .closeCause(CloseCause.IDLE).retainVolumeUntil(T.plusSeconds(9))
                .retainedVolumes(List.of(RetainedVolume.of("old00001", VolumeRef.of("vol-old"), T.plusSeconds(10))))
                .slots(Map.of("primary", running, "worker", failed)).quota(WorkspaceQuota.of(2, 1, "4", "8Gi"))
                .createdAt(T).lastActivityAt(T.plusSeconds(11)).build();
    }

    /**
     * @param session
     *            the session id
     * @return a record with an attachment, a rule, a last workspace and an unannounced reset
     */
    public static SessionSandboxOptions everyField(SessionId session) {
        final SandboxWorkspaceId workspace = SandboxWorkspaceId.of("wsm:00000000-0000-0000-0000-000000000042");
        return SessionSandboxOptions.builder().session(session)
                .setBy(WorkspaceOwner.of(TenantId.of("tenant-x"), Principal.user("alice"))).workspace(workspace)
                .unattached(UnattachedRule.REJECT).lastWorkspaceId(SandboxWorkspaceId.of("ws:previous"))
                .unannouncedReset(UnannouncedReset.of(workspace, "primary", T.plusSeconds(1)))
                .updatedAt(T.plusSeconds(2)).build();
    }
}
