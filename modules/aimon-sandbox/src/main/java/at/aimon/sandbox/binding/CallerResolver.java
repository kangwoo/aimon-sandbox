package at.aimon.sandbox.binding;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import at.aimon.core.base.Principal;
import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.workspace.TenantId;
import at.aimon.sandbox.workspace.WorkspaceOwner;

/**
 * Turns a principal into the {@link WorkspaceOwner} it acts as, applying the principal gate
 * (docs/design/workspace-sandbox-binding.md §4). Shared by the default binding policy and the manager's
 * {@code close}/{@code reopen}, so every entry point applies the same gate.
 *
 * <p>
 * With {@code require-principal} only USER and GROUP principals pass, and SYSTEM/SERVICE principals listed in
 * {@code allowed-system-principals}; an absent principal is rejected. Without it an absent principal acts as
 * {@link WorkspaceOwner#anonymous anonymous} in {@link TenantId#DEFAULT}.
 */
public final class CallerResolver {

    private final SandboxSettings settings;
    private final SandboxTenantResolver tenantResolver;
    /** The tenant the host named for these calls; {@code null} for the resolver's own answer. */
    private final TenantId requested;

    /**
     * @param settings
     *            the settings
     * @param tenantResolver
     *            the tenant resolver
     */
    public CallerResolver(SandboxSettings settings, SandboxTenantResolver tenantResolver) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.tenantResolver = Objects.requireNonNull(tenantResolver, "tenantResolver must not be null");
        this.requested = null;
    }

    private CallerResolver(CallerResolver base, TenantId requested) {
        this.settings = base.settings;
        this.tenantResolver = base.tenantResolver;
        this.requested = Objects.requireNonNull(requested, "requested must not be null");
    }

    /**
     * <b>Internal.</b> Public only for use across this library's packages: not supported API, and it may change in
     * any release.
     *
     * <p>
     *
     * @param tenant
     *            the tenant the host names for the calls (docs/design/workspace-sandbox-binding.md §4)
     * @return a resolver that places every principal in it — when {@link SandboxTenantResolver#resolve(Principal,
     *         TenantId)} accepts the principal there — and an absent principal ({@code require-principal} off) as
     *         {@code anonymous} in it
     */
    public CallerResolver inTenant(TenantId tenant) {
        return new CallerResolver(this, tenant);
    }

    /**
     * <b>Internal.</b> Public only for use across this library's packages: not supported API, and it may change in
     * any release.
     *
     * <p>
     *
     * @param requestAttributes
     *            a binding context's request attributes ({@code sandbox.tenant}, prefix stripped)
     * @return this resolver, or one {@link #inTenant in} the tenant the request names
     * @throws BindingRejectedException
     *             for a blank tenant
     */
    public CallerResolver forRequest(Map<String, String> requestAttributes) {
        final String tenant = requestAttributes.get(SlotChoice.TENANT_ATTRIBUTE);
        if (tenant == null) {
            return this;
        }
        if (tenant.isBlank()) {
            throw new BindingRejectedException("the request's " + SandboxRequestAttributes.TENANT + " is blank");
        }
        return inTenant(TenantId.of(tenant));
    }

    /**
     * <b>Internal.</b> Public only for use across this library's packages: not supported API, and it may change in
     * any release.
     *
     * @return the tenant the host named, when it did
     */
    public Optional<TenantId> requestedTenant() {
        return Optional.ofNullable(requested);
    }

    /**
     * @param principal
     *            the executing principal
     * @return who it acts as
     * @throws BindingRejectedException
     *             when the gate refuses it
     */
    public WorkspaceOwner callerOf(Optional<Principal> principal) {
        if (principal.isEmpty()) {
            if (settings.requirePrincipal()) {
                throw new BindingRejectedException("a sandbox needs a USER or GROUP principal, and this execution has "
                        + "none (require-principal is on)");
            }
            // No principal to check membership of: a named tenant other than the single tenant would let an anonymous
            // execution into any tenant's shared workspaces.
            if (requested != null && !requested.equals(TenantId.DEFAULT)) {
                throw new BindingRejectedException("an execution without a principal cannot act in tenant '" + requested
                        + "'; only a principal's tenant can be named");
            }
            return WorkspaceOwner.anonymous(TenantId.DEFAULT);
        }
        final Principal p = principal.get();
        if (settings.requirePrincipal() && !p.isUser() && !p.isGroup()
                && !settings.allowedSystemPrincipals().contains(p.getId())) {
            throw new BindingRejectedException("a sandbox needs a USER or GROUP principal, not " + p.getType() + " '"
                    + p.getId() + "' (require-principal is on; list it in allowed-system-principals to " + "allow it)");
        }
        return ownerOf(p);
    }

    /**
     * The owner a principal is recorded as, without the gate (a session's owner is not the executing principal).
     *
     * @param principal
     *            the principal
     * @return {@code (tenant, TYPE:id)}
     * @throws BindingRejectedException
     *             when the tenant resolver has no tenant for it
     */
    public WorkspaceOwner ownerOf(Principal principal) {
        if (requested != null) {
            final TenantId tenant = tenantResolver.resolve(principal, requested);
            if (!requested.equals(tenant)) {
                throw new BindingRejectedException(
                        "principal '" + principal.getId() + "' may not act in tenant '" + requested + "'");
            }
            return WorkspaceOwner.of(requested, principal);
        }
        final TenantId tenant = tenantResolver.resolve(principal);
        if (tenant == null) {
            throw new BindingRejectedException("no tenant is known for principal '" + principal.getId() + "'");
        }
        return WorkspaceOwner.of(tenant, principal);
    }
}
