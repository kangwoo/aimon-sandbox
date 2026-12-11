package at.aimon.sandbox.opensandbox;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.net.ssl.SSLContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import at.aimon.sandbox.provider.ProviderVolume;
import at.aimon.sandbox.provider.SandboxLabels;
import at.aimon.sandbox.provider.SandboxProviderException;
import at.aimon.sandbox.provider.VolumeInUseException;
import at.aimon.sandbox.provider.VolumeRef;

/**
 * Deletes and lists workspace volumes as the named volumes OpenSandbox's Docker runtime creates for them
 * (docs/design/workspace-sandbox-opensandbox.md §3.4), through the Docker Engine API of the host the server runs
 * containers on. A volume is this deployment's by its name prefix ({@code SandboxLabels.volumePrefix}); nothing outside
 * {@code aimon-} names is ever deleted.
 *
 * <p>
 * <b>Mounted.</b> A volume is mounted while any container — running or stopped — names it: Docker refuses to remove it
 * until every such container is gone, with 409, which is {@link VolumeInUseException}.
 *
 * <p>
 * <b>Reaching the daemon.</b> Over TCP only — the JDK's HTTP client cannot speak to a unix socket. Expose the API
 * through a socket proxy that allows {@code GET /volumes}, {@code DELETE /volumes/{name}} and
 * {@code GET /containers/json} and nothing else, or over TLS with {@link Builder#sslContext}.
 *
 * <pre>{@code
 * OpenSandboxProviderConfig.builder()...volumeReclaimer(
 *         DockerVolumeReclaimer.builder().endpoint(URI.create("http://docker-socket-proxy:2375")).build())
 * }</pre>
 */
public final class DockerVolumeReclaimer implements VolumeReclaimer {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI endpoint;
    private final HttpClient http;
    private final Duration requestTimeout;

    private DockerVolumeReclaimer(Builder builder) {
        final URI given = Objects.requireNonNull(builder.endpoint, "endpoint must not be null");
        this.endpoint = given.getPath() == null || given.getPath().isEmpty() ? given.resolve("/") : given;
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

    @Override
    public List<ProviderVolume> list(Map<String, String> labels) {
        final String deployment = labels.get(SandboxLabels.DEPLOYMENT);
        final String prefix = deployment == null ? "aimon-" : SandboxLabels.volumePrefix(deployment);
        final HttpResponse<byte[]> response = send(request("volumes?filters=" + filter("name", prefix)).GET().build());
        check(response, "listing volumes");
        final List<ProviderVolume> volumes = new ArrayList<>();
        // The name filter matches anywhere in the name: the prefix is checked again here.
        for (JsonNode volume : json(response).path("Volumes")) {
            final String name = volume.path("Name").asText();
            if (name.startsWith(prefix)) {
                volumes.add(ProviderVolume.of(VolumeRef.of(name), Map.of(), mounted(name)));
            }
        }
        return volumes;
    }

    @Override
    public void delete(VolumeRef ref) {
        final String name = ref.name();
        if (!name.startsWith("aimon-")) {
            throw new IllegalArgumentException("refusing to delete volume '" + name + "': not a workspace volume");
        }
        final HttpResponse<byte[]> response = send(
                request("volumes/" + URLEncoder.encode(name, StandardCharsets.UTF_8)).DELETE().build());
        if (response.statusCode() == 404) {
            return;
        }
        if (response.statusCode() == 409) {
            throw new VolumeInUseException(ref);
        }
        check(response, "deleting volume " + name);
    }

    private boolean mounted(String name) {
        final HttpResponse<byte[]> response = send(
                request("containers/json?all=true&filters=" + filter("volume", name)).GET().build());
        check(response, "listing the containers of volume " + name);
        return json(response).size() > 0;
    }

    private static String filter(String key, String value) {
        final String json = "{\"" + key + "\":[" + JSON.getNodeFactory().textNode(value) + "]}";
        return URLEncoder.encode(json, StandardCharsets.UTF_8);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(endpoint.resolve(path)).timeout(requestTimeout).header("Accept",
                "application/json");
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new SandboxProviderException("the Docker API is unreachable: " + e.getMessage(),
                    SandboxProviderException.Kind.TRANSIENT, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxProviderException("interrupted calling the Docker API",
                    SandboxProviderException.Kind.TRANSIENT, e);
        }
    }

    private static void check(HttpResponse<byte[]> response, String what) {
        final int status = response.statusCode();
        if (status / 100 == 2) {
            return;
        }
        throw new SandboxProviderException(
                what + " failed with HTTP " + status + ": " + new String(response.body(), StandardCharsets.UTF_8),
                status >= 500 ? SandboxProviderException.Kind.TRANSIENT : SandboxProviderException.Kind.PERMANENT,
                null);
    }

    private static JsonNode json(HttpResponse<byte[]> response) {
        try {
            return JSON.readTree(response.body());
        } catch (IOException e) {
            throw new SandboxProviderException("the Docker API answered something that is not JSON",
                    SandboxProviderException.Kind.TRANSIENT, e);
        }
    }

    /** Builder for {@link DockerVolumeReclaimer}. */
    public static final class Builder {
        private URI endpoint;
        private SSLContext sslContext;
        private Duration requestTimeout = Duration.ofSeconds(30);

        private Builder() {
        }

        /** The Engine API over TCP, e.g. {@code http://docker-socket-proxy:2375} or {@code https://host:2376}. */
        public Builder endpoint(URI endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /** The TLS context of an {@code https} endpoint (client certificate included); {@code null} for default. */
        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = sslContext;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
            return this;
        }

        public DockerVolumeReclaimer build() {
            return new DockerVolumeReclaimer(this);
        }
    }
}
