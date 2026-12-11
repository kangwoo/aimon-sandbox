package at.aimon.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import at.aimon.sandbox.profile.SandboxProfile;
import at.aimon.sandbox.profile.SeedSpec;
import at.aimon.sandbox.profile.SharedAccess;
import at.aimon.sandbox.provider.Capability;
import at.aimon.sandbox.provider.CredentialScope;
import at.aimon.sandbox.provider.ProviderCapabilities;
import at.aimon.sandbox.testkit.LocalProcessSandboxProvider;
import at.aimon.sandbox.testkit.SandboxTestProfiles;

/**
 * One case per startup rule (docs/design/workspace-sandbox-configuration.md §3, and the refusals of implementation
 * steps 3 and 4).
 */
class SandboxStartupValidatorTest {

    private static final ProviderCapabilities LOCAL = ProviderCapabilities
            .of(EnumSet.of(Capability.EXEC, Capability.FILES, Capability.EXPIRY), Duration.ofHours(24));

    private static List<String> violations(SandboxSettings settings, ProviderCapabilities capabilities, boolean tenants,
            boolean owners) {
        try {
            SandboxStartupValidator.validate(settings,
                    new SandboxStartupValidator.Wiring(capabilities, tenants, owners));
            return List.of();
        } catch (SandboxConfigurationException e) {
            return e.violations();
        }
    }

    private static List<String> violations(SandboxProfile profile) {
        return violations(SandboxTestProfiles.settings(profile).build(), LOCAL, false, false);
    }

    private static SandboxProfile.Builder local() {
        return SandboxTestProfiles.local("p");
    }

    @Test
    void aValidConfigurationPasses() {
        assertThatNoException().isThrownBy(
                () -> SandboxStartupValidator.validate(SandboxTestProfiles.settings(local().build()).build(),
                        new SandboxStartupValidator.Wiring(LOCAL, false, false)));
    }

    @Test
    void deploymentIsRequiredAndLabelSafe() {
        assertThat(
                violations(SandboxTestProfiles.settings(local().build()).deployment(null).build(), LOCAL, false, false))
                .anyMatch(v -> v.contains("deployment is required"));
        assertThat(violations(SandboxTestProfiles.settings(local().build()).deployment("Acme Prod").build(), LOCAL,
                false, false)).anyMatch(v -> v.contains("not label-safe"));
    }

    @Test
    void terminateAfterIsRequiredAndWithinTheProvidersMaxExpiry() {
        assertThat(violations(local().terminateAfter(null).build()))
                .anyMatch(v -> v.contains("terminate-after is " + "required"));
        assertThat(violations(local().terminateAfter(Duration.ofHours(25)).build()))
                .anyMatch(v -> v.contains("exceeds the provider's max-expiry"));
        assertThat(violations(local().terminateAfter(Duration.ZERO).build()))
                .anyMatch(v -> v.contains("terminate-after must be positive"));
    }

    @Test
    void pauseAfterIsRejectedUntilStepSeven() {
        assertThat(violations(local().pauseAfter(Duration.ofMinutes(5)).build()))
                .anyMatch(v -> v.contains("pause-after requires PAUSE_RESUME"));
    }

    @Test
    void theWorkspaceVolumeNeedsSharedVolumeAndIsMountedOnceAndSeedIsStillRejected() {
        assertThat(violations(local().sharedAccess(SharedAccess.RW).build()))
                .anyMatch(v -> v.contains("does not advertise [SHARED_VOLUME]"));
        assertThat(violations(local().persistentRoot(true).build()))
                .anyMatch(v -> v.contains("does not advertise [SHARED_VOLUME]"));
        assertThat(violations(local().persistentRoot(true).sharedAccess(SharedAccess.RO).build()))
                .anyMatch(v -> v.contains("mounted once"));
        assertThat(violations(local().seed(SeedSpec.git("https://x/r.git", null, null)).build()))
                .anyMatch(v -> v.contains("seed is not supported"));
    }

    private static final ProviderCapabilities VAULT = ProviderCapabilities.builder()
            .advertised(EnumSet.of(Capability.EXEC, Capability.FILES, Capability.EXPIRY, Capability.EGRESS_POLICY,
                    Capability.CREDENTIAL_INJECTION))
            .maxExpiry(Duration.ofHours(24))
            .credentialScopes(Map.of("gh-read", CredentialScope
                    .builder().hosts(Set.of("github.com")).methods(Set.of("GET")).paths(List.of("/repos/*")).build(),
                    "gh-write",
                    CredentialScope.builder().hosts(Set.of("github.com")).methods(Set.of("POST"))
                            .paths(List.of("/repos/*")).build(),
                    "gh-any", CredentialScope.builder().hosts(Set.of("github.com")).build(), "api",
                    CredentialScope.builder().hosts(Set.of("api.example.com")).build(), "wild",
                    CredentialScope.builder().hosts(Set.of("*.example.com")).build()))
            .build();

    private static List<String> vaultViolations(SandboxProfile profile) {
        return violations(SandboxTestProfiles.settings(profile).build(), VAULT, false, false);
    }

    @Test
    void credentialBindingsThatAreDisjointAndCoveredByEgressPass() {
        assertThat(vaultViolations(local().egress(List.of("github.com", "*.example.com"))
                .credentials(List.of("gh-read", "gh-write", "api")).build())).isEmpty();
    }

    @Test
    void unknownCredentialBindingsAreRefused() {
        assertThat(vaultViolations(local().egress(List.of("github.com")).credentials(List.of("gh")).build()))
                .anyMatch(v -> v.contains("unknown credential binding 'gh'"));
    }

    @Test
    void overlappingCredentialBindingsAreRefused() {
        assertThat(vaultViolations(
                local().egress(List.of("github.com")).credentials(List.of("gh-read", "gh-any")).build()))
                .anyMatch(v -> v.contains("'gh-read' and 'gh-any' overlap"));
    }

    @Test
    void credentialsNeedAnEgressThatAllowsEveryBindingHost() {
        assertThat(vaultViolations(local().credentials(List.of("gh-read")).build()))
                .anyMatch(v -> v.contains("credentials need an explicit egress allow-list"));
        assertThat(vaultViolations(local().egress(List.of("example.com")).credentials(List.of("api", "wild")).build()))
                .anyMatch(v -> v.contains("'api' targets host 'api.example.com'"))
                .anyMatch(v -> v.contains("'wild' targets host '*.example.com'"));
        assertThat(vaultViolations(local().egress(List.of("*.example.com")).credentials(List.of("wild")).build()))
                .isEmpty();
    }

    @Test
    void theProfilesRuntimeClassMustBeTheProvidersOwn() {
        final ProviderCapabilities kata = ProviderCapabilities.builder()
                .advertised(EnumSet.of(Capability.EXEC, Capability.FILES, Capability.EXPIRY, Capability.RUNTIME_CLASS))
                .runtimeClass("kata").build();

        assertThat(violations(SandboxTestProfiles.settings(local().runtimeClass("gvisor").build()).build(), kata, false,
                false)).anyMatch(v -> v.contains("runtime-class 'gvisor' is not the provider's runtime class"));
        assertThat(violations(SandboxTestProfiles.settings(local().runtimeClass("kata").build()).build(), kata, false,
                false)).isEmpty();
        // Without a class on the provider, only a waived request passes (local development).
        assertThat(violations(local().runtimeClass("gvisor").build())).anyMatch(v -> v.contains("none declared"));
        assertThat(violations(local().runtimeClass("gvisor").insecureAllow(
                Set.of(Capability.HARDENED_SECURITY_CONTEXT, Capability.NETWORK_ISOLATION, Capability.RUNTIME_CLASS))
                .build())).isEmpty();
    }

    @Test
    void orphanGraceMustExceedProvisionTimeout() {
        assertThat(violations(SandboxTestProfiles.settings(local().build()).orphanGrace(Duration.ofMinutes(5)).build(),
                LOCAL, false, false)).anyMatch(v -> v.contains("orphan-grace PT5M must exceed provision-timeout"));
        assertThat(violations(SandboxTestProfiles.settings(local().build()).lostConfirmAfter(Duration.ZERO).build(),
                LOCAL, false, false)).anyMatch(v -> v.contains("lost-confirm-after must be positive"));
    }

    @Test
    void requiredCapabilitiesMustBeAdvertised() {
        final List<String> found = violations(
                SandboxProfile.builder().name("p").image("i").terminateAfter(Duration.ofHours(1)).build());

        assertThat(found)
                .anyMatch(v -> v.contains("does not advertise [NETWORK_ISOLATION, " + "HARDENED_SECURITY_CONTEXT]")
                        || v.contains("does not advertise [HARDENED_SECURITY_CONTEXT, " + "NETWORK_ISOLATION]"));
    }

    @Test
    void insecureAllowCannotWaiveNonIsolationCapabilities() {
        assertThat(violations(local().insecureAllow(Set.of(Capability.HARDENED_SECURITY_CONTEXT,
                Capability.NETWORK_ISOLATION, Capability.CREDENTIAL_INJECTION)).build()))
                .anyMatch(v -> v.contains("insecure-allow may only waive"));
    }

    @Test
    void requirePrincipalNeedsATenantResolverAndASessionOwnerLookup() {
        final SandboxSettings settings = SandboxTestProfiles.settings(local().build()).requirePrincipal(true).build();

        assertThat(violations(settings, LOCAL, false, false)).anyMatch(v -> v.contains("SandboxTenantResolver"))
                .anyMatch(v -> v.contains("SessionOwnerLookup"));
        assertThat(violations(settings, LOCAL, true, true)).isEmpty();
    }

    @Test
    void theDefaultProfileMustBeDefined() {
        assertThat(violations(SandboxTestProfiles.settings(local().build()).defaultProfile("missing").build(), LOCAL,
                false, false)).anyMatch(v -> v.contains("default-profile 'missing'"));
        assertThat(violations(SandboxTestProfiles.settings().build(), LOCAL, false, false))
                .anyMatch(v -> v.contains("default-profile is required"));
    }

    @Test
    void admissionIsNeverAllowAllByAccident() {
        assertThat(violations(SandboxTestProfiles.settings(local().build()).maxRunningPerTenant(0).build(), LOCAL,
                false, false)).anyMatch(v -> v.contains("max-running-per-tenant"));
        assertThat(violations(
                SandboxTestProfiles.settings(local().build()).maxRunningPerTenant(SandboxSettings.UNLIMITED).build(),
                LOCAL, false, false)).isEmpty();
    }

    @Test
    void maxManagedPerOwnerIsAtLeastOneOrUnlimited() {
        assertThat(violations(SandboxTestProfiles.settings(local().build()).maxManagedPerOwner(0).build(), LOCAL, false,
                false)).anyMatch(v -> v.contains("max-managed-per-owner"));
        assertThat(violations(
                SandboxTestProfiles.settings(local().build()).maxManagedPerOwner(SandboxSettings.UNLIMITED).build(),
                LOCAL, false, false)).isEmpty();
        assertThat(violations(SandboxTestProfiles.settings(local().build()).maxManagedPerOwner(1).build(), LOCAL, false,
                false)).isEmpty();
    }

    @Test
    void timingsMustBePositiveAndProfilesUnique() {
        assertThat(violations(SandboxTestProfiles.settings(local().build(), local().build())
                .shellLockWait(Duration.ZERO).casRetries(-1).build(), LOCAL, false, false))
                .anyMatch(v -> v.contains("shell-lock-wait must be positive")).anyMatch(v -> v.contains("cas-retries"))
                .anyMatch(v -> v.contains("defined twice"));
    }

    @Test
    void everyViolationIsReportedAtOnce() {
        try (LocalProcessSandboxProvider provider = LocalProcessSandboxProvider.builder().build()) {
            assertThatThrownBy(() -> WorkspaceSandbox.builder()
                    .settings(SandboxTestProfiles
                            .settings(local().pauseAfter(Duration.ofMinutes(1)).credentials(List.of("c")).build())
                            .deployment("BAD").build())
                    .provider(provider).build()).isInstanceOfSatisfying(SandboxConfigurationException.class,
                            e -> assertThat(e.violations()).hasSizeGreaterThanOrEqualTo(3));
        }
    }

    @Test
    void anExplicitBackgroundCommandTimeoutMustBePositive() {
        assertThat(violations(local().backgroundCommandTimeout(Duration.ZERO).build()))
                .anyMatch(v -> v.contains("background-command-timeout must be positive, got PT0S"));
        assertThat(violations(local().backgroundCommandTimeout(Duration.ofSeconds(-1)).build()))
                .anyMatch(v -> v.contains("background-command-timeout must be positive"));
        assertThat(violations(local().build())).isEmpty();
        // Above the heartbeat limit is legal: the command then lives on only while something else keeps the slot awake.
        assertThat(violations(local().backgroundCommandTimeout(Duration.ofHours(6)).build())).isEmpty();
    }

    @Test
    void terminateAfterMustSpanSeveralActivityWrites() {
        final SandboxSettings tooShort = SandboxTestProfiles
                .settings(local().terminateAfter(Duration.ofSeconds(60)).build())
                .activityWriteInterval(Duration.ofSeconds(30)).build();
        final SandboxSettings enough = SandboxTestProfiles
                .settings(local().terminateAfter(Duration.ofSeconds(90)).build())
                .activityWriteInterval(Duration.ofSeconds(30)).build();

        assertThat(violations(tooShort, LOCAL, false, false))
                .anyMatch(v -> v.contains("terminate-after PT1M must be at least 3 × activity-write-interval"));
        assertThat(violations(enough, LOCAL, false, false)).isEmpty();
    }

    @Test
    void runtimesMayNameOnlyWhatTheSeedChecks() {
        assertThat(violations(local().runtimes(Set.of("python3")).build())).isEmpty();
        assertThat(violations(local().runtimes(Set.of("python3", "node")).build()))
                .anyMatch(v -> v.contains("runtimes may only name [python3], not [node]"));
    }

    @Test
    void aNodeIdWithBlanksIsRefused() {
        assertThat(
                violations(SandboxTestProfiles.settings(local().build()).nodeId("pod 7").build(), LOCAL, false, false))
                .anyMatch(v -> v.contains("node-id 'pod 7'"));
    }
}
