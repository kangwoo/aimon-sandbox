package at.aimon.sandbox.binding;

import at.aimon.core.base.Principal;
import at.aimon.sandbox.workspace.TenantId;

/**
 * Maps a principal to its tenant (docs/design/workspace-sandbox-binding.md §4) — core's {@link Principal} has no tenant
 * field. Required when {@code require-principal} is on; the single-tenant default puts everyone in
 * {@link TenantId#DEFAULT}.
 *
 * <p>
 * <b>A tenant the host names.</b> Where one principal belongs to several tenants — a user in two organisations — the
 * principal alone cannot say which one a call acts in. The host then names it: per execution with the request attribute
 * {@link SandboxRequestAttributes#TENANT}, per management call with {@code SandboxWorkspaces.inTenant} or
 * {@code SandboxAdministration.inTenant}. The library asks {@link #resolve(Principal, TenantId)} whether the principal
 * may act in that tenant; a host with such principals overrides it with its membership check.
 */
@FunctionalInterface
public interface SandboxTenantResolver {

    /** Every principal in {@link TenantId#DEFAULT}. */
    SandboxTenantResolver SINGLE_TENANT = principal -> TenantId.DEFAULT;

    /**
     * @param principal
     *            the principal
     * @return its tenant, or {@code null} when it has none (the binding is then rejected)
     */
    TenantId resolve(Principal principal);

    /**
     * The tenant a principal acts in when the host named one for the call. Fails closed by default: the named tenant is
     * accepted only when it is the one {@link #resolve(Principal)} gives — so naming a tenant never widens what a
     * principal reaches. Override it to accept every tenant the principal is a member of.
     *
     * @param principal
     *            the principal
     * @param requested
     *            the tenant the host named for this call
     * @return {@code requested} when the principal may act in it; {@code null} otherwise (the call is then rejected).
     *         Returning another tenant is treated as {@code null}
     */
    default TenantId resolve(Principal principal, TenantId requested) {
        final TenantId own = resolve(principal);
        return requested.equals(own) ? own : null;
    }
}
