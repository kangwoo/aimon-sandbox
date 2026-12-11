package at.aimon.sandbox.profile;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The configured profiles and which one a new slot gets when its binding requires none
 * (docs/design/workspace-sandbox-binding.md §3; docs/design/workspace-sandbox-configuration.md §2.1). A slot keeps the
 * profile it was created with even when a redeploy changes the default (docs/design/workspace-sandbox-binding.md §5).
 *
 * <p>
 * The set can be replaced while the assembly runs ({@code WorkspaceSandbox.reloadProfiles},
 * docs/design/workspace-sandbox-configuration.md §3.3): every read sees one whole set, the old or the new, never a mix.
 * Two reads in a row may see different sets; nothing here relies on them agreeing.
 */
public final class SandboxProfileRegistry {

    /** One whole configuration: replaced at once, never changed in place. */
    private static final class Snapshot {
        private final Map<String, SandboxProfile> profiles;
        private final String defaultProfile;

        private Snapshot(Collection<SandboxProfile> profiles, String defaultProfile) {
            final Map<String, SandboxProfile> byName = new LinkedHashMap<>();
            for (SandboxProfile profile : Objects.requireNonNull(profiles, "profiles must not be null")) {
                if (byName.put(profile.name(), profile) != null) {
                    throw new IllegalArgumentException("duplicate profile name: " + profile.name());
                }
            }
            this.profiles = Map.copyOf(byName);
            this.defaultProfile = Objects.requireNonNull(defaultProfile, "defaultProfile must not be null");
        }
    }

    private volatile Snapshot current;

    /**
     * @param profiles
     *            the profiles
     * @param defaultProfile
     *            the default profile's name (validated at startup, not here)
     */
    public SandboxProfileRegistry(Collection<SandboxProfile> profiles, String defaultProfile) {
        this.current = new Snapshot(profiles, defaultProfile);
    }

    /**
     * Replaces the whole set at once. Validate first: this checks only that names are unique.
     *
     * <p>
     * <b>Internal.</b> Public only for use across this library's packages: not supported API, and it may change in
     * any release. Use {@code WorkspaceSandbox.reloadProfiles}, which runs the startup checks first.
     *
     * @param profiles
     *            the new profiles
     * @param defaultProfile
     *            the new default profile's name
     */
    public void replace(Collection<SandboxProfile> profiles, String defaultProfile) {
        this.current = new Snapshot(profiles, defaultProfile);
    }

    /**
     * @param name
     *            the profile name
     * @return the profile, when configured
     */
    public Optional<SandboxProfile> find(String name) {
        return Optional.ofNullable(current.profiles.get(name));
    }

    /** @return the default profile's name */
    public String defaultProfileName() {
        return current.defaultProfile;
    }

    /** @return every profile by name */
    public Map<String, SandboxProfile> all() {
        return current.profiles;
    }

    /**
     * The longest {@code terminateAfter} among the configured profiles — what the janitor applies to a slot whose
     * profile was removed, so it is never terminated earlier than any live profile would be.
     *
     * @return the longest {@code terminateAfter}
     */
    public Optional<Duration> longestTerminateAfter() {
        return current.profiles.values().stream().flatMap(p -> p.terminateAfter().stream()).max(Duration::compareTo);
    }
}
