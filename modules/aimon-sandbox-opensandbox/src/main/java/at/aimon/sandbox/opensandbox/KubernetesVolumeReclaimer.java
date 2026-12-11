package at.aimon.sandbox.opensandbox;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import at.aimon.sandbox.provider.ProviderVolume;
import at.aimon.sandbox.provider.SandboxLabels;
import at.aimon.sandbox.provider.SandboxProviderException;
import at.aimon.sandbox.provider.VolumeInUseException;
import at.aimon.sandbox.provider.VolumeRef;

/**
 * Deletes and lists workspace volumes as the PVCs OpenSandbox's Kubernetes runtime creates for them
 * (docs/design/workspace-sandbox-opensandbox.md §3.4), through the Kubernetes API of the namespace the server puts its
 * sandboxes in. OpenSandbox has no volume API of its own and puts no label on such a claim, so a claim is this
 * deployment's by its name prefix ({@code SandboxLabels.volumePrefix}); nothing outside {@code aimon-} names is ever
 * deleted.
 *
 * <p>
 * <b>Mounted.</b> A claim is mounted while a pod of the namespace that has not ended names it, and while it is
 * {@code Terminating}: {@code pvc-protection} keeps a deleted claim until its last pod is gone, and a new sandbox on it
 * would wait out the server's 60 seconds and fail. Deleting a mounted claim answers {@link VolumeInUseException}; the
 * janitor tries again on a later pass.
 *
 * <p>
 * <b>Permissions.</b> The service account needs {@code get}, {@code list} and {@code delete} on
 * {@code persistentvolumeclaims} and {@code list} on {@code pods} in that namespace — nothing cluster-wide.
 *
 * <pre>{@code
 * OpenSandboxProviderConfig.builder()...volumeReclaimer(KubernetesVolumeReclaimer.inCluster("opensandbox"))
 * }</pre>
 */
public final class KubernetesVolumeReclaimer implements VolumeReclaimer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path SERVICE_ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private static final int PAGE = 500;

    private final URI apiServer;
    private final String namespace;
    private final Supplier<String> token;
    private final HttpClient http;
    private final Duration requestTimeout;

    private KubernetesVolumeReclaimer(Builder builder) {
        this.apiServer = Objects.requireNonNull(builder.apiServer, "apiServer must not be null");
        this.namespace = Objects.requireNonNull(builder.namespace, "namespace must not be null");
        this.token = builder.token;
        this.requestTimeout = builder.requestTimeout;
        final HttpClient.Builder http = HttpClient.newBuilder().connectTimeout(requestTimeout);
        if (builder.sslContext != null) {
            http.sslContext(builder.sslContext);
        }
        this.http = http.build();
    }

    /** @return a new builder */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * The reclaimer of a JVM running in a pod: the API server from {@code KUBERNETES_SERVICE_HOST} and
     * {@code KUBERNETES_SERVICE_PORT}, the pod's service account token (read on every call, so a rotated token is
     * used) and its CA.
     *
     * @param namespace
     *            the namespace OpenSandbox creates sandboxes and their claims in
     * @return the reclaimer
     * @throws IllegalStateException
     *             outside a pod
     */
    public static KubernetesVolumeReclaimer inCluster(String namespace) {
        final String host = System.getenv("KUBERNETES_SERVICE_HOST");
        final String port = System.getenv("KUBERNETES_SERVICE_PORT");
        if (host == null || port == null) {
            throw new IllegalStateException("not running in a Kubernetes pod: KUBERNETES_SERVICE_HOST is not set");
        }
        final String authority = host.contains(":") ? "[" + host + "]" : host;
        return builder().apiServer(URI.create("https://" + authority + ":" + port)).namespace(namespace)
                .token(() -> read(SERVICE_ACCOUNT.resolve("token")))
                .sslContext(trusting(SERVICE_ACCOUNT.resolve("ca.crt"))).build();
    }

    @Override
    public List<ProviderVolume> list(Map<String, String> labels) {
        final String deployment = labels.get(SandboxLabels.DEPLOYMENT);
        final String prefix = deployment == null ? "aimon-" : SandboxLabels.volumePrefix(deployment);
        final Set<String> mounted = claimsInUse();
        final List<ProviderVolume> volumes = new ArrayList<>();
        for (JsonNode claim : pages("persistentvolumeclaims")) {
            final String name = claim.path("metadata").path("name").asText();
            if (!name.startsWith(prefix)) {
                continue;
            }
            final boolean terminating = !claim.path("metadata").path("deletionTimestamp").isMissingNode();
            volumes.add(ProviderVolume.of(VolumeRef.of(name), Map.of(), terminating || mounted.contains(name)));
        }
        return volumes;
    }

    @Override
    public void delete(VolumeRef ref) {
        final String name = ref.name();
        if (!name.startsWith("aimon-")) {
            throw new IllegalArgumentException("refusing to delete claim '" + name + "': not a workspace volume");
        }
        if (claimsInUse().contains(name)) {
            throw new VolumeInUseException(ref);
        }
        final HttpResponse<byte[]> current = send(request(claimPath(name)).GET().build());
        if (current.statusCode() == 404) {
            return;
        }
        check(current, "reading claim " + name);
        if (!json(current).path("metadata").path("deletionTimestamp").isMissingNode()) {
            throw new VolumeInUseException(ref);
        }
        final HttpResponse<byte[]> deleted = send(request(claimPath(name)).DELETE().build());
        if (deleted.statusCode() != 404) {
            check(deleted, "deleting claim " + name);
        }
    }

    /** The claims a pod of the namespace that has not ended still names. */
    private Set<String> claimsInUse() {
        final Set<String> used = new HashSet<>();
        for (JsonNode pod : pages("pods")) {
            final String phase = pod.path("status").path("phase").asText("");
            if (phase.equals("Succeeded") || phase.equals("Failed")) {
                continue;
            }
            for (JsonNode volume : pod.path("spec").path("volumes")) {
                final JsonNode claim = volume.path("persistentVolumeClaim").path("claimName");
                if (claim.isTextual()) {
                    used.add(claim.asText());
                }
            }
        }
        return used;
    }

    private List<JsonNode> pages(String resource) {
        final List<JsonNode> items = new ArrayList<>();
        String next = null;
        do {
            final String query = "?limit=" + PAGE
                    + (next == null ? "" : "&continue=" + URLEncoder.encode(next, StandardCharsets.UTF_8));
            final HttpResponse<byte[]> response = send(
                    request("/api/v1/namespaces/" + namespace + "/" + resource + query).GET().build());
            check(response, "listing " + resource);
            final JsonNode body = json(response);
            body.path("items").forEach(items::add);
            final String token = body.path("metadata").path("continue").asText("");
            next = token.isEmpty() ? null : token;
        } while (next != null);
        return items;
    }

    private String claimPath(String name) {
        return "/api/v1/namespaces/" + namespace + "/persistentvolumeclaims/"
                + URLEncoder.encode(name, StandardCharsets.UTF_8);
    }

    private HttpRequest.Builder request(String path) {
        final HttpRequest.Builder request = HttpRequest.newBuilder(apiServer.resolve(path)).timeout(requestTimeout)
                .header("Accept", "application/json");
        if (token != null) {
            request.header("Authorization", "Bearer " + token.get().strip());
        }
        return request;
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new SandboxProviderException("the Kubernetes API is unreachable: " + e.getMessage(),
                    SandboxProviderException.Kind.TRANSIENT, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxProviderException("interrupted calling the Kubernetes API",
                    SandboxProviderException.Kind.TRANSIENT, e);
        }
    }

    private static void check(HttpResponse<byte[]> response, String what) {
        final int status = response.statusCode();
        if (status / 100 == 2) {
            return;
        }
        final SandboxProviderException.Kind kind = status == 429 || status >= 500
                ? SandboxProviderException.Kind.TRANSIENT
                : SandboxProviderException.Kind.PERMANENT;
        throw new SandboxProviderException(
                what + " failed with HTTP " + status + ": " + new String(response.body(), StandardCharsets.UTF_8), kind,
                null);
    }

    private static JsonNode json(HttpResponse<byte[]> response) {
        try {
            return JSON.readTree(response.body());
        } catch (IOException e) {
            throw new SandboxProviderException("the Kubernetes API answered something that is not JSON",
                    SandboxProviderException.Kind.TRANSIENT, e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new SandboxProviderException("cannot read " + file + ": " + e.getMessage(),
                    SandboxProviderException.Kind.TRANSIENT, e);
        }
    }

    /**
     * @param caFile
     *            a PEM file of the CA certificates to trust
     * @return a TLS context trusting only them
     */
    public static SSLContext trusting(Path caFile) {
        try (InputStream in = Files.newInputStream(caFile)) {
            final KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("ca-" + i++, certificate);
            }
            final TrustManagerFactory trust = TrustManagerFactory
                    .getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("cannot trust the CA in " + caFile + ": " + e.getMessage(), e);
        }
    }

    /** Builder for {@link KubernetesVolumeReclaimer}. */
    public static final class Builder {
        private URI apiServer;
        private String namespace;
        private Supplier<String> token;
        private SSLContext sslContext;
        private Duration requestTimeout = Duration.ofSeconds(30);

        private Builder() {
        }

        /** The API server, e.g. {@code https://kubernetes.default.svc}. */
        public Builder apiServer(URI apiServer) {
            this.apiServer = apiServer;
            return this;
        }

        /** The namespace OpenSandbox creates sandboxes and their claims in. */
        public Builder namespace(String namespace) {
            this.namespace = namespace;
            return this;
        }

        /** The bearer token, read on every call; {@code null} for none. */
        public Builder token(Supplier<String> token) {
            this.token = token;
            return this;
        }

        /** The TLS context for the API server; {@code null} for the JVM's default trust. */
        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
            return this;
        }

        public KubernetesVolumeReclaimer build() {
            return new KubernetesVolumeReclaimer(this);
        }
    }
}
