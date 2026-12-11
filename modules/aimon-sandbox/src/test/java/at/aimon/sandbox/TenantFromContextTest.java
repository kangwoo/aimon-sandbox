package at.aimon.sandbox;

import static at.aimon.sandbox.SandboxHarness.bash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.session.SessionId;
import at.aimon.core.base.Principal;
import at.aimon.core.environment.ExecutionEnvironment;
import at.aimon.core.environment.UnavailableExecutionEnvironment;
import at.aimon.sandbox.binding.BindingRejectedException;
import at.aimon.sandbox.binding.SandboxTenantResolver;
import at.aimon.sandbox.workspace.CreateWorkspace;
import at.aimon.sandbox.workspace.SandboxWorkspaceId;
import at.aimon.sandbox.workspace.SessionSandboxOptions;
import at.aimon.sandbox.workspace.TenantId;
import at.aimon.sandbox.workspace.WorkspaceOwner;
import at.aimon.sandbox.workspace.WorkspaceView;

/**
 * A tenant the host names for a call (docs/design/workspace-sandbox-binding.md §4): a principal in several tenants —
 * alice in two organisations — acts in the one the request attribute or {@code inTenant} names, and only where the
 * resolver accepts her.
 */
class TenantFromContextTest {

    private static final TenantId OU_A = TenantId.of("ou-a");
    private static final TenantId OU_B = TenantId.of("ou-b");
    private static final Principal ALICE = Principal.user("alice");
    private static final Principal BOB = Principal.user("bob");
    private static final Principal OU_A_GROUP = Principal.group("ou-a", "OU A");
    private static final Principal OPERATOR = Principal.service("ops", "Operations");
    private static final Map<String, Set<TenantId>> MEMBERS = Map.of("alice", Set.of(OU_A, OU_B), "bob", Set.of(OU_B),
            "ou-a", Set.of(OU_A));

    /** No principal has a tenant of its own: every call must name one, and membership decides. */
    private static final SandboxTenantResolver MEMBERSHIP = new SandboxTenantResolver() {
        @Override
        public TenantId resolve(Principal principal) {
            return null;
        }

        @Override
        public TenantId resolve(Principal principal, TenantId requested) {
            return MEMBERS.getOrDefault(principal.getId(), Set.of()).contains(requested) ? requested : null;
        }
    };

    private SandboxHarness harness = SandboxHarness.builder().tenantResolver(MEMBERSHIP)
            .sessionOwnerLookup(id -> Optional.of(ALICE)).settings(s -> s.allowSharedWorkspaces(true)).build();

    @AfterEach
    void close() {
        harness.close();
    }

    private static Map<String, String> in(TenantId tenant) {
        return Map.of("sandbox.tenant", tenant.value());
    }

    private static Map<String, String> in(TenantId tenant, SandboxWorkspaceId workspace) {
        return Map.of("sandbox.tenant", tenant.value(), "sandbox.workspace", workspace.value());
    }

    private static String unavailable(ExecutionEnvironment environment) {
        assertThat(environment).isInstanceOf(UnavailableExecutionEnvironment.class);
        return ((UnavailableExecutionEnvironment) environment).message();
    }

    @Test
    @DisplayName("a turn acts in the tenant its request names: the session's derived workspace is created there")
    void aTurnActsInTheNamedTenant() throws Exception {
        final SessionId session = SessionId.generate();

        assertThat(bash(harness.mainTurn(session, ALICE, in(OU_B)), "echo hi").stdout()).contains("hi");

        assertThat(harness.record(session).owner()).isEqualTo(WorkspaceOwner.of(OU_B, ALICE));
        assertThat(unavailable(harness.mainTurn(SessionId.generate(), ALICE)))
                .as("without a named tenant this resolver knows none").contains("no tenant is known");
        assertThat(unavailable(harness.mainTurn(SessionId.generate(), BOB, in(OU_A))))
                .contains("may not act in tenant 'ou-a'");
    }

    @Test
    @DisplayName("a managed workspace created in one tenant is used only by turns acting in it")
    void aManagedWorkspaceStaysInItsTenant() throws Exception {
        final SandboxWorkspaceId shared = SandboxAdministration.of(harness.sandbox).inTenant(OU_A).create(
                CreateWorkspace.builder().name("ou-a build").access(SandboxSettings.WorkspaceAccess.TENANT).build(),
                OU_A_GROUP, OPERATOR).id();

        assertThat(harness.store.find(shared).orElseThrow().owner()).isEqualTo(WorkspaceOwner.of(OU_A, OU_A_GROUP));
        assertThat(bash(harness.mainTurn(SessionId.generate(), ALICE, in(OU_A, shared)), "echo ok").stdout())
                .contains("ok");
        assertThatThrownBy(() -> bash(harness.mainTurn(SessionId.generate(), ALICE, in(OU_B, shared)), "true"))
                .as("the same user acting for her other organisation").hasMessageContaining("not permitted");
        assertThat(unavailable(harness.mainTurn(SessionId.generate(), BOB, in(OU_A, shared))))
                .contains("may not act in tenant 'ou-a'");
    }

    @Test
    @DisplayName("a fork acts in its parent's tenant, though it carries no request attributes")
    void aForkActsInItsParentsTenant() throws Exception {
        final ExecutionEnvironment parent = harness.mainTurn(SessionId.generate(), ALICE, in(OU_A));
        bash(parent, "echo parent > /workspace/f");

        assertThat(bash(harness.fork(parent, ALICE), "cat /workspace/f").stdout()).contains("parent");
        final ExecutionEnvironment bobs = harness.routine(at.aimon.core.agent.ExecutionId.generate(), BOB, in(OU_B));
        bash(bobs, "true");
        assertThatThrownBy(() -> bash(harness.fork(bobs, ALICE), "true"))
                .as("alice is a member of ou-b too, but the parent's workspace is bob's")
                .hasMessageContaining("not permitted");
    }

    @Test
    @DisplayName("management calls act in the tenant inTenant names")
    void managementActsInTheNamedTenant() {
        final SandboxWorkspaces inA = harness.sandbox.workspaces().inTenant(OU_A);
        final WorkspaceView created = inA.create(CreateWorkspace.named("alice in a"), ALICE);

        assertThat(created.owner()).isEqualTo(WorkspaceOwner.of(OU_A, ALICE));
        assertThat(inA.describe(created.id(), ALICE)).isPresent();
        assertThat(harness.sandbox.workspaces().inTenant(OU_B).describe(created.id(), ALICE))
                .as("alice acting for ou-b does not see ou-a's workspace").isEmpty();
        assertThatThrownBy(() -> harness.sandbox.workspaces().inTenant(OU_A).create(CreateWorkspace.named("b"), BOB))
                .isInstanceOf(BindingRejectedException.class);

        final SessionId session = SessionId.generate();
        inA.setSessionOptions(session, SessionSandboxOptions.Update.attach(created.id()), ALICE);
        assertThat(harness.sandbox.workspaces().inTenant(OU_A).sessionOptions(session, ALICE)).isPresent();
    }

    @Test
    @DisplayName("the default resolver accepts a named tenant only when it is the principal's own")
    void theDefaultFailsClosed() throws Exception {
        harness.close();
        harness = SandboxHarness.standard();

        assertThat(bash(harness.mainTurn(SessionId.generate(), ALICE, in(TenantId.DEFAULT)), "echo ok").stdout())
                .contains("ok");
        assertThat(unavailable(harness.mainTurn(SessionId.generate(), ALICE, in(OU_A))))
                .contains("may not act in tenant 'ou-a'");
        assertThat(unavailable(harness.mainTurn(SessionId.generate(), ALICE, Map.of("sandbox.tenant", " "))))
                .contains("blank");
    }

    @Test
    @DisplayName("an execution without a principal cannot name a tenant: there is no one to check membership of")
    void anAnonymousExecutionCannotNameATenant() {
        assertThat(unavailable(harness.mainTurn(SessionId.generate(), null, in(OU_A))))
                .contains("without a principal cannot act in tenant 'ou-a'");
        assertThatThrownBy(() -> harness.sandbox.workspaces().inTenant(OU_A).create(CreateWorkspace.named("x"), null))
                .isInstanceOf(BindingRejectedException.class);
    }

    @Test
    @DisplayName("an operator provisions and reopens a workspace in its owner's tenant, whatever tenant it acts in")
    void theOperatorGatesTheOwnerInItsOwnTenant() {
        final SandboxAdministration admin = SandboxAdministration.of(harness.sandbox);
        final SandboxWorkspaceId bobs = harness.sandbox.workspaces().inTenant(OU_B)
                .create(CreateWorkspace.named("bob in b"), BOB).id();
        harness.sandbox.workspaces().inTenant(OU_B).close(bobs, BOB);

        assertThat(admin.inTenant(OU_A).reopen(bobs, OPERATOR).owner()).isEqualTo(WorkspaceOwner.of(OU_B, BOB));
        assertThat(admin.provision(bobs, OPERATOR).slot("primary").orElseThrow().state())
                .isEqualTo(at.aimon.sandbox.workspace.SlotState.RUNNING);
    }
}
