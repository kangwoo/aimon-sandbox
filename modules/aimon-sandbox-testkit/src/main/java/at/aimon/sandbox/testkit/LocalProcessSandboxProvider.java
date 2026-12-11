package at.aimon.sandbox.testkit;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import at.aimon.sandbox.provider.Capability;
import at.aimon.sandbox.provider.CreateSpec;
import at.aimon.sandbox.provider.ProviderCapabilities;
import at.aimon.sandbox.provider.ProviderSandbox;
import at.aimon.sandbox.provider.ProviderSandboxRef;
import at.aimon.sandbox.provider.ProviderSandboxState;
import at.aimon.sandbox.provider.ProviderVolume;
import at.aimon.sandbox.provider.SandboxConnection;
import at.aimon.sandbox.provider.SandboxLabels;
import at.aimon.sandbox.provider.SandboxNotFoundException;
import at.aimon.sandbox.provider.SandboxProvider;
import at.aimon.sandbox.provider.SandboxProviderException;
import at.aimon.sandbox.provider.SharedVolumes;
import at.aimon.sandbox.provider.VolumeInUseException;
import at.aimon.sandbox.provider.VolumeMount;
import at.aimon.sandbox.provider.VolumeRef;

/**
 * A {@link SandboxProvider} made of temporary directories and local processes — <b>for tests only. It isolates nothing;
 * never use it in production.</b> It exists so the manager, the binding, the environment provider and core's tools can
 * be tested together without Docker (docs/design/workspace-sandbox-testing.md §2.1), and it passes
 * {@code SandboxProviderContract}.
 *
 * <p>
 * Each sandbox is a directory {@code {base}/{id}}; a sandbox path {@code /p} is the host path {@code {base}/{id}/p},
 * so {@code /workspace} is {@code {base}/{id}/workspace}. Commands run as the JVM's user in a process group of their
 * own ({@code perl setpgrp}), with {@code /workspace} (and {@code /usr/bin/sha256sum}) rewritten to host paths
 * <i>textually</i> in the command, the working directory and the files API, and host paths rewritten back in the
 * output. The limit that follows: a path assembled at runtime ({@code cd /work"space"}) is not translated and reaches
 * the host. Other absolute paths ({@code /tmp}) are the host's.
 *
 * <p>
 * A shim directory first on every command's {@code PATH} holds a perl {@code flock} (only {@code -w N FD} and
 * {@code -n FD}) when the host has none, an {@code rg} stub that fails loudly when the host has no ripgrep
 * ({@link #hostHasRipgrep()} tells tests whether real searches can run), and {@code sha256sum}.
 *
 * <p>
 * <p>
 * With {@link Builder#sharedVolumes(boolean)} it also advertises {@link Capability#SHARED_VOLUME}: a volume is a host
 * directory {@code {base}/.volumes/{name}} that a sandbox mounting it takes in — moved to the mount path when the
 * sandbox is created, moved back when it is destroyed — so commands, output translation and the files API see an
 * ordinary directory. One sandbox mounts a volume at a time (a second create naming it fails, like a
 * {@code ReadWriteOnce} claim), and {@code readOnly} is not enforced.
 *
 * <p>
 * Advertises {@link Capability#EXEC}, {@link Capability#FILES} and {@link Capability#EXPIRY} otherwise. Expiry is
 * enforced
 * lazily against the injected clock: an expired sandbox is destroyed on the next {@code status}, {@code connect} or
 * {@code list}. Profiles used with it waive {@code HARDENED_SECURITY_CONTEXT} and {@code NETWORK_ISOLATION}
 * ({@link SandboxTestProfiles}).
 */
public final class LocalProcessSandboxProvider implements SandboxProvider {

    /** The provider name in every {@link ProviderSandboxRef} this provider returns. */
    public static final String NAME = "local";

    static final String BASE_PATH = "/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin";

    private static final Logger log = LoggerFactory.getLogger(LocalProcessSandboxProvider.class);

    private final Path base;
    private final boolean ownBase;
    private final Path shims;
    private final Clock clock;
    private final Duration maxExpiry;
    private final Path volumes;
    /** Volume name → the sandbox that has it mounted. */
    private final Map<String, LocalSandbox> mounted = new ConcurrentHashMap<>();
    private final Map<String, LocalSandbox> sandboxes = new ConcurrentHashMap<>();
    private final AtomicInteger counter = new AtomicInteger();

    private LocalProcessSandboxProvider(Builder builder) {
        try {
            final Path requested = builder.baseDirectory != null
                    ? Files.createDirectories(builder.baseDirectory)
                    : Files.createTempDirectory("aimon-sandbox-");
            // Real path: on macOS the temp dir is under /var, a link to /private/var, and a command's `pwd` prints
            // the real one — the reverse translation of output must match what the process sees.
            this.base = requested.toRealPath();
            this.shims = Files.createDirectories(base.resolve(".shims"));
            installShims(shims);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot prepare the local sandbox base directory", e);
        }
        this.ownBase = builder.baseDirectory == null;
        this.clock = Objects.requireNonNull(builder.clock, "clock must not be null");
        this.maxExpiry = builder.maxExpiry;
        try {
            this.volumes = builder.sharedVolumes ? Files.createDirectories(base.resolve(".volumes")) : null;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot prepare the local volume directory", e);
        }
    }

    /**
     * @param name
     *            a volume
     * @return where its files are on the host now: inside the sandbox mounting it, else in the volume directory
     */
    public Path volumeHostPath(String name) {
        if (volumes == null) {
            throw new IllegalStateException("this local provider was built without shared volumes");
        }
        final LocalSandbox holder = mounted.get(name);
        if (holder != null) {
            return holder.volumeMounts.get(name);
        }
        return volumes.resolve(name);
    }

    /** @return a new builder */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Whether the host has a real ripgrep on the provider's {@code PATH} — looked up the way the seed does, with
     * {@code /bin/bash -c 'command -v rg'} (a login shell's function or alias does not count). Tests that need real
     * {@code rg --json} output gate on it with {@code assumeTrue}.
     *
     * @return whether {@code rg} exists on the host
     */
    public static boolean hostHasRipgrep() {
        return hostHas("rg");
    }

    static boolean hostHas(String tool) {
        try {
            final ProcessBuilder probe = new ProcessBuilder("/bin/bash", "-c", "command -v " + tool)
                    .redirectErrorStream(true);
            probe.environment().put("PATH", BASE_PATH);
            final Process process = probe.start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void installShims(Path shims) throws IOException {
        if (!hostHas("flock")) {
            copyResource("flock", shims.resolve("flock"));
        }
        if (!hostHas("rg")) {
            copyResource("rg", shims.resolve("rg"));
        }
        final String sha = Stream
                .of("/usr/bin/sha256sum", "/sbin/sha256sum", "/usr/local/bin/sha256sum", "/opt/homebrew/bin/sha256sum")
                .filter(p -> Files.isExecutable(Path.of(p))).findFirst().orElse(null);
        if (sha != null) {
            // A link, not a script: macOS assesses a freshly written executable on its first run, which can take
            // longer than a seed's timeout.
            Files.createSymbolicLink(shims.resolve("sha256sum"), Path.of(sha));
        } else {
            linkShared(shims.resolve("sha256sum"), "#!/bin/sh\nexec /usr/bin/shasum -a 256 \"$@\"\n");
        }
    }

    private static void copyResource(String name, Path target) throws IOException {
        try (InputStream in = LocalProcessSandboxProvider.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IOException("missing testkit resource " + name);
            }
            linkShared(target, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /**
     * Links {@code target} to one host-wide copy of a shim script, keyed by its content: macOS assesses a freshly
     * written executable on its first run, which under load takes longer than a seed's timeout, so every provider
     * writing its own copy made each first {@code flock} a stall. A link to a copy that already ran starts at once.
     * The shared copies live in a directory of this user's own, mode 700; when that directory is not this user's or
     * others can reach it (a shared {@code /tmp}), the provider keeps a copy of its own instead of running one that
     * another user could swap.
     */
    private static void linkShared(Path target, String content) throws IOException {
        linkShared(target, content, Path.of(System.getProperty("java.io.tmpdir"),
                "aimon-sandbox-shims-" + System.getProperty("user.name").replaceAll("[^A-Za-z0-9._-]", "_")));
    }

    static void linkShared(Path target, String content, Path directory) throws IOException {
        final byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        final String key;
        try {
            key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is a required JDK algorithm", e);
        }
        if (!ownPrivateDirectory(directory, Files.getOwner(target.getParent()))) {
            writeExecutable(target, content);
            return;
        }
        final Path shared = directory.resolve(key + "-" + target.getFileName());
        if (!Files.isExecutable(shared) || !Arrays.equals(Files.readAllBytes(shared), bytes)) {
            // Written aside and moved: a concurrent JVM never runs a half-written shim.
            final Path temporary = Files.createTempFile(shared.getParent(), key, ".tmp");
            writeExecutable(temporary, content);
            Files.move(temporary, shared, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        Files.createSymbolicLink(target, shared);
    }

    /** Creates {@code directory} mode 700 if it is missing; whether it is now {@code owner}'s and closed to others. */
    private static boolean ownPrivateDirectory(Path directory, UserPrincipal owner) throws IOException {
        final Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rwx------");
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(ownerOnly));
        } catch (FileAlreadyExistsException e) {
            // Someone's: checked below.
        }
        return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS).equals(owner)
                && Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS).equals(ownerOnly);
    }

    private static void writeExecutable(Path target, String content) throws IOException {
        Files.writeString(target, content);
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** @return the directory every sandbox lives under */
    public Path baseDirectory() {
        return base;
    }

    /**
     * @param ref
     *            a sandbox of this provider
     * @return the host directory that is its {@code /}
     */
    public Path hostRoot(ProviderSandboxRef ref) {
        return require(ref).dir;
    }

    /**
     * @param ref
     *            a sandbox of this provider
     * @return its current expiry
     */
    public Optional<Instant> expiryOf(ProviderSandboxRef ref) {
        return Optional.ofNullable(sandboxes.get(ref.sandboxId())).map(sandbox -> sandbox.expiresAt);
    }

    /** @return how many sandboxes exist */
    public int sandboxCount() {
        expireDue();
        return sandboxes.size();
    }

    @Override
    public ProviderCapabilities capabilities() {
        final EnumSet<Capability> advertised = EnumSet.of(Capability.EXEC, Capability.FILES, Capability.EXPIRY);
        if (volumes != null) {
            advertised.add(Capability.SHARED_VOLUME);
        }
        return ProviderCapabilities.of(advertised, maxExpiry);
    }

    @Override
    public synchronized ProviderSandboxRef create(CreateSpec spec) {
        expireDue();
        final String key = spec.labels().get(SandboxLabels.SANDBOX_KEY);
        if (key != null) {
            for (LocalSandbox existing : sandboxes.values()) {
                if (key.equals(existing.labels.get(SandboxLabels.SANDBOX_KEY))) {
                    return existing.ref;
                }
            }
        }
        final String id = "local-" + counter.incrementAndGet();
        final Path dir = base.resolve(id);
        try {
            Files.createDirectories(dir.resolve("workspace"));
            Files.createDirectories(dir.resolve("tmp"));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create sandbox directory " + dir, e);
        }
        final LocalSandbox sandbox = new LocalSandbox(ProviderSandboxRef.of(NAME, id), dir, spec.labels(),
                spec.expiresAt(), spec.environment(), clock.instant());
        if (!spec.volumes().isEmpty()) {
            mountVolumes(sandbox, spec.volumes());
        }
        sandboxes.put(id, sandbox);
        return sandbox.ref;
    }

    @Override
    public Optional<ProviderSandbox> status(ProviderSandboxRef ref) {
        expireDue();
        return Optional.ofNullable(sandboxes.get(ref.sandboxId())).map(LocalSandbox::describe);
    }

    /** Not advertised. */
    @Override
    public void pause(ProviderSandboxRef ref) {
        throw new UnsupportedOperationException("LocalProcessSandboxProvider does not advertise PAUSE_RESUME");
    }

    /** Not advertised. */
    @Override
    public void resume(ProviderSandboxRef ref) {
        throw new UnsupportedOperationException("LocalProcessSandboxProvider does not advertise PAUSE_RESUME");
    }

    @Override
    public void extendExpiry(ProviderSandboxRef ref, Instant until) {
        expireDue();
        final LocalSandbox sandbox = require(ref);
        synchronized (sandbox) {
            if (until.isAfter(sandbox.expiresAt)) {
                sandbox.expiresAt = until;
            }
        }
    }

    @Override
    public void destroy(ProviderSandboxRef ref) {
        final LocalSandbox sandbox = sandboxes.remove(ref.sandboxId());
        if (sandbox != null) {
            sandbox.destroyed = true;
            sandbox.killAll();
            unmountVolumes(sandbox);
            deleteTree(sandbox.dir);
        }
    }

    /** Moves each volume into the new sandbox; refused, with nothing moved, when one is mounted elsewhere. */
    private synchronized void mountVolumes(LocalSandbox sandbox, List<VolumeMount> mounts) {
        if (volumes == null) {
            throw new SandboxProviderException("this local provider was built without shared volumes",
                    SandboxProviderException.Kind.PERMANENT, null);
        }
        for (VolumeMount mount : mounts) {
            if (mounted.containsKey(mount.volume().name())) {
                deleteTree(sandbox.dir);
                throw new SandboxProviderException("volume " + mount.volume() + " is mounted by another sandbox");
            }
        }
        for (VolumeMount mount : mounts) {
            final String name = mount.volume().name();
            final Path target = sandbox.dir.resolve(mount.mountPath().substring(1)).normalize();
            try {
                final Path source = Files.createDirectories(volumes.resolve(name));
                Files.createDirectories(target.getParent());
                Files.deleteIfExists(target);
                Files.move(source, target);
            } catch (IOException e) {
                // Nothing half-mounted outlives the failed create: what moved goes back, the directory goes.
                unmountVolumes(sandbox);
                deleteTree(sandbox.dir);
                throw new SandboxProviderException(
                        "cannot mount volume " + name + " at " + mount.mountPath() + ": " + e.getMessage(),
                        SandboxProviderException.Kind.TRANSIENT, e);
            }
            sandbox.volumeMounts.put(name, target);
            mounted.put(name, sandbox);
        }
    }

    private synchronized void unmountVolumes(LocalSandbox sandbox) {
        sandbox.volumeMounts.forEach((name, target) -> {
            try {
                if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(target, volumes.resolve(name));
                } else {
                    Files.createDirectories(volumes.resolve(name));
                }
            } catch (IOException e) {
                log.warn("Could not unmount volume {} from {}: {}", name, sandbox.ref, e.getMessage());
            }
            mounted.remove(name, sandbox);
        });
        sandbox.volumeMounts.clear();
    }

    /** The volumes, when built with them: listed by the deployment's name prefix. */
    private final class LocalVolumes implements SharedVolumes {
        @Override
        public List<ProviderVolume> list(Map<String, String> labels) {
            final String deployment = labels.get(SandboxLabels.DEPLOYMENT);
            final String prefix = deployment == null ? "" : SandboxLabels.volumePrefix(deployment);
            final java.util.TreeSet<String> names = new java.util.TreeSet<>(mounted.keySet());
            try (Stream<Path> listing = Files.list(volumes)) {
                listing.forEach(path -> names.add(path.getFileName().toString()));
            } catch (IOException e) {
                throw new UncheckedIOException("cannot list the local volumes", e);
            }
            final List<ProviderVolume> found = new ArrayList<>();
            for (String name : names) {
                if (name.startsWith(prefix)) {
                    found.add(ProviderVolume.of(VolumeRef.of(name), Map.of(), mounted.containsKey(name)));
                }
            }
            return found;
        }

        @Override
        public void delete(VolumeRef ref) {
            synchronized (LocalProcessSandboxProvider.this) {
                if (mounted.containsKey(ref.name())) {
                    throw new VolumeInUseException(ref);
                }
                deleteTree(volumes.resolve(ref.name()));
            }
        }
    }

    @Override
    public List<ProviderSandbox> list(Map<String, String> labels) {
        expireDue();
        final List<ProviderSandbox> matching = new ArrayList<>();
        for (LocalSandbox sandbox : sandboxes.values()) {
            if (sandbox.labels.entrySet().containsAll(labels.entrySet())) {
                matching.add(sandbox.describe());
            }
        }
        matching.sort(Comparator.comparing(s -> s.ref().sandboxId()));
        return matching;
    }

    /** @return the volumes when built with {@link Builder#sharedVolumes(boolean)}, else empty */
    @Override
    public Optional<SharedVolumes> sharedVolumes() {
        return volumes == null ? Optional.empty() : Optional.of(new LocalVolumes());
    }

    @Override
    public SandboxConnection connect(ProviderSandboxRef ref) {
        expireDue();
        return new LocalConnection(require(ref), shims);
    }

    private LocalSandbox require(ProviderSandboxRef ref) {
        final LocalSandbox sandbox = NAME.equals(ref.provider()) ? sandboxes.get(ref.sandboxId()) : null;
        if (sandbox == null) {
            throw new SandboxNotFoundException(ref);
        }
        return sandbox;
    }

    private void expireDue() {
        final Instant now = clock.instant();
        for (LocalSandbox sandbox : List.copyOf(sandboxes.values())) {
            if (!now.isBefore(sandbox.expiresAt)) {
                log.debug("Local sandbox {} expired at {}", sandbox.ref, sandbox.expiresAt);
                destroy(sandbox.ref);
            }
        }
    }

    /**
     * Kills every command still running, and what they left running in their process groups. Sandbox directories are
     * kept unless the provider created its own base directory, which is then deleted — a test's sandboxes do not
     * outlive it.
     */
    @Override
    public void close() {
        for (LocalSandbox sandbox : sandboxes.values()) {
            sandbox.killAll();
            if (volumes != null) {
                // Back into the volume directory: a provider on the same base directory finds them there.
                unmountVolumes(sandbox);
            }
        }
        if (ownBase) {
            sandboxes.clear();
            deleteTree(base);
        }
    }

    static void deleteTree(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.debug("Could not delete {}: {}", path, e.getMessage());
                }
            });
        } catch (IOException | UncheckedIOException e) {
            log.debug("Could not delete {}: {}", root, e.getMessage());
        }
    }

    /**
     * One sandbox: a directory, its labels, its expiry, the commands running in it and every process group a command
     * started — a command's {@code sleep 600 &} stays in its group after the command ends, and a real sandbox would
     * take it along when destroyed.
     */
    static final class LocalSandbox {
        final ProviderSandboxRef ref;
        final Path dir;
        final Map<String, String> labels;
        final Map<String, String> environment;
        final Set<LocalRunningCommand> running = ConcurrentHashMap.newKeySet();
        /** Volume name → where it is mounted in this sandbox's directory. */
        final Map<String, Path> volumeMounts = new ConcurrentHashMap<>();
        /** Process group id → its leader's start time, which tells a reused pid from the group's own leader. */
        final Map<Long, Optional<Instant>> processGroups = new ConcurrentHashMap<>();
        final Instant createdAt;
        volatile Instant expiresAt;
        volatile boolean destroyed;

        LocalSandbox(ProviderSandboxRef ref, Path dir, Map<String, String> labels, Instant expiresAt,
                Map<String, String> environment, Instant createdAt) {
            this.ref = ref;
            this.createdAt = createdAt;
            this.dir = dir;
            this.labels = Map.copyOf(labels);
            this.expiresAt = expiresAt;
            this.environment = Map.copyOf(environment);
        }

        ProviderSandbox describe() {
            return ProviderSandbox.of(ref, ProviderSandboxState.RUNNING, labels, expiresAt, createdAt);
        }

        /**
         * @throws SandboxNotFoundException
         *             once this sandbox was destroyed, as a real provider answers
         */
        void requireLive() {
            if (destroyed) {
                throw new SandboxNotFoundException(ref);
            }
        }

        void killAll() {
            for (LocalRunningCommand command : List.copyOf(running)) {
                command.kill();
            }
            processGroups.forEach((pgid, started) -> {
                // A live process with the group's id that started later is a reused pid, not this group's leader.
                final boolean reused = ProcessHandle.of(pgid).flatMap(handle -> handle.info().startInstant())
                        .map(start -> started.map(start::isAfter).orElse(true)).orElse(false);
                if (!reused) {
                    killGroup(pgid);
                }
            });
        }

        private static void killGroup(long pgid) {
            try {
                final Process kill = new ProcessBuilder("/bin/kill", "-KILL", "--", "-" + pgid).start();
                kill.getInputStream().readAllBytes();
                kill.getErrorStream().readAllBytes();
                kill.waitFor(5, TimeUnit.SECONDS);
            } catch (IOException e) {
                log.debug("Could not kill process group {}: {}", pgid, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Builder for {@link LocalProcessSandboxProvider}. */
    public static final class Builder {
        private Path baseDirectory;
        private Clock clock = Clock.systemUTC();
        private Duration maxExpiry;
        private boolean sharedVolumes;

        private Builder() {
        }

        /** Whether to advertise {@code SHARED_VOLUME}, with volumes as host directories; off by default. */
        public Builder sharedVolumes(boolean sharedVolumes) {
            this.sharedVolumes = sharedVolumes;
            return this;
        }

        /** Default: a fresh temp directory, deleted by {@link LocalProcessSandboxProvider#close()}. */
        public Builder baseDirectory(Path baseDirectory) {
            this.baseDirectory = baseDirectory;
            return this;
        }

        /** The clock expiry is enforced against. */
        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** The longest expiry to advertise, or {@code null} for none. */
        public Builder maxExpiry(Duration maxExpiry) {
            this.maxExpiry = maxExpiry;
            return this;
        }

        public LocalProcessSandboxProvider build() {
            return new LocalProcessSandboxProvider(this);
        }
    }
}
