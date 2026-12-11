package at.aimon.sandbox.opensandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import at.aimon.sandbox.provider.ProviderVolume;
import at.aimon.sandbox.provider.SandboxLabels;
import at.aimon.sandbox.provider.VolumeInUseException;
import at.aimon.sandbox.provider.VolumeRef;

/** The built-in {@link VolumeReclaimer}s against fakes of the two APIs they speak. */
class VolumeReclaimersTest {

    private static final String PREFIX = SandboxLabels.volumePrefix("prod");
    private static final Map<String, String> PROD = Map.of(SandboxLabels.DEPLOYMENT, "prod");

    /** A tiny HTTP fake: answers by "METHOD path" (query stripped), records every request line. */
    abstract static class Fake {
        HttpServer server;
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());

        @BeforeEach
        void start() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                final String query = exchange.getRequestURI().getRawQuery();
                requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                        + (query == null ? "" : "?" + URLDecoder.decode(query, StandardCharsets.UTF_8)));
                final Object[] answer = answer(exchange);
                final byte[] body = ((String) answer[1]).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders((int) answer[0], body.length == 0 ? -1 : body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
        }

        @AfterEach
        void stop() {
            server.stop(0);
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        abstract Object[] answer(HttpExchange exchange);
    }

    @Nested
    class Kubernetes extends Fake {
        /** claim name → terminating */
        final Map<String, Boolean> claims = new LinkedHashMap<>();
        final List<String> podClaims = new ArrayList<>();

        @Override
        Object[] answer(HttpExchange exchange) {
            final String path = exchange.getRequestURI().getPath();
            final String method = exchange.getRequestMethod();
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer t0ken");
            if (path.equals("/api/v1/namespaces/sbx/persistentvolumeclaims")) {
                final StringBuilder items = new StringBuilder();
                claims.forEach((name, terminating) -> items.append(items.length() == 0 ? "" : ",")
                        .append("{\"metadata\":{\"name\":\"").append(name).append('"')
                        .append(terminating ? ",\"deletionTimestamp\":\"2026-01-01T00:00:00Z\"" : "").append("}}"));
                return new Object[]{200, "{\"metadata\":{},\"items\":[" + items + "]}"};
            }
            if (path.equals("/api/v1/namespaces/sbx/pods")) {
                final StringBuilder items = new StringBuilder();
                for (String claim : podClaims) {
                    items.append(items.length() == 0 ? "" : ",").append(
                            "{\"status\":{\"phase\":\"Running\"},\"spec\":{\"volumes\":[{\"persistentVolumeClaim\":"
                                    + "{\"claimName\":\"" + claim + "\"}}]}}");
                }
                items.append(items.length() == 0 ? "" : ",").append(
                        "{\"status\":{\"phase\":\"Succeeded\"},\"spec\":{\"volumes\":[{\"persistentVolumeClaim\":"
                                + "{\"claimName\":\"" + PREFIX + "done\"}}]}}");
                return new Object[]{200, "{\"metadata\":{},\"items\":[" + items + "]}"};
            }
            final String name = path.substring(path.lastIndexOf('/') + 1);
            if (!claims.containsKey(name)) {
                return new Object[]{404, "{}"};
            }
            if (method.equals("DELETE")) {
                claims.remove(name);
                return new Object[]{200, "{}"};
            }
            return new Object[]{200, "{\"metadata\":{\"name\":\"" + name + "\""
                    + (claims.get(name) ? ",\"deletionTimestamp\":\"x\"" : "") + "}}"};
        }

        private KubernetesVolumeReclaimer reclaimer() {
            return KubernetesVolumeReclaimer.builder().apiServer(uri()).namespace("sbx").token(() -> "t0ken\n").build();
        }

        @Test
        void listsThisDeploymentsClaimsWithWhatMountsThem() {
            claims.put(PREFIX + "free", false);
            claims.put(PREFIX + "used", false);
            claims.put(PREFIX + "terminating", false);
            claims.put(PREFIX + "done", false);
            claims.put("aimon-other000-x", false);
            claims.put("data-postgres-0", false);
            claims.put(PREFIX + "terminating", true);
            podClaims.add(PREFIX + "used");

            assertThat(reclaimer().list(PROD)).extracting(v -> v.ref().name() + "=" + v.mounted()).containsExactly(
                    PREFIX + "free=false", PREFIX + "used=true", PREFIX + "terminating=true", PREFIX + "done=false");
        }

        @Test
        void deletesAFreeClaimAndRefusesAMountedOrTerminatingOne() {
            claims.put(PREFIX + "free", false);
            claims.put(PREFIX + "used", false);
            claims.put(PREFIX + "terminating", true);
            podClaims.add(PREFIX + "used");

            reclaimer().delete(VolumeRef.of(PREFIX + "free"));
            reclaimer().delete(VolumeRef.of(PREFIX + "gone"));

            assertThat(claims).doesNotContainKey(PREFIX + "free");
            assertThatThrownBy(() -> reclaimer().delete(VolumeRef.of(PREFIX + "used")))
                    .isInstanceOf(VolumeInUseException.class);
            assertThatThrownBy(() -> reclaimer().delete(VolumeRef.of(PREFIX + "terminating")))
                    .isInstanceOf(VolumeInUseException.class);
            assertThatThrownBy(() -> reclaimer().delete(VolumeRef.of("data-postgres-0")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(requests).noneMatch(r -> r.startsWith("DELETE") && !r.contains("/" + PREFIX + "free"));
        }
    }

    @Nested
    class Docker extends Fake {
        final Map<String, Boolean> volumes = new LinkedHashMap<>();

        @Override
        Object[] answer(HttpExchange exchange) {
            final String path = exchange.getRequestURI().getPath();
            final String query = URLDecoder.decode(String.valueOf(exchange.getRequestURI().getRawQuery()),
                    StandardCharsets.UTF_8);
            if (path.equals("/volumes") && exchange.getRequestMethod().equals("GET")) {
                final StringBuilder items = new StringBuilder();
                volumes.keySet().forEach(name -> items.append(items.length() == 0 ? "" : ",").append("{\"Name\":\"")
                        .append(name).append("\"}"));
                return new Object[]{200, "{\"Volumes\":[" + items + "]}"};
            }
            if (path.equals("/containers/json")) {
                final String name = query.replaceAll(".*\"volume\":\\[\"([^\"]+)\"].*", "$1");
                return new Object[]{200, volumes.getOrDefault(name, false) ? "[{\"Id\":\"c\"}]" : "[]"};
            }
            final String name = path.substring("/volumes/".length());
            if (!volumes.containsKey(name)) {
                return new Object[]{404, "{}"};
            }
            if (volumes.get(name)) {
                return new Object[]{409, "{\"message\":\"volume is in use\"}"};
            }
            volumes.remove(name);
            return new Object[]{204, ""};
        }

        private DockerVolumeReclaimer reclaimer() {
            return DockerVolumeReclaimer.builder().endpoint(uri()).build();
        }

        @Test
        void listsByPrefixAndTellsMountedOnes() {
            volumes.put(PREFIX + "free", false);
            volumes.put(PREFIX + "used", true);
            volumes.put("x-" + PREFIX + "contains-the-prefix", false);

            final List<ProviderVolume> listed = reclaimer().list(PROD);

            assertThat(listed).extracting(v -> v.ref().name() + "=" + v.mounted())
                    .containsExactly(PREFIX + "free=false", PREFIX + "used=true");
            assertThat(requests.get(0)).contains("\"name\":[\"" + PREFIX + "\"]");
        }

        @Test
        void deletesAFreeVolumeAndMapsInUse() {
            volumes.put(PREFIX + "free", false);
            volumes.put(PREFIX + "used", true);

            reclaimer().delete(VolumeRef.of(PREFIX + "free"));
            reclaimer().delete(VolumeRef.of(PREFIX + "gone"));

            assertThat(volumes).containsOnlyKeys(PREFIX + "used");
            assertThatThrownBy(() -> reclaimer().delete(VolumeRef.of(PREFIX + "used")))
                    .isInstanceOf(VolumeInUseException.class);
            assertThatThrownBy(() -> reclaimer().delete(VolumeRef.of("mysql-data")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
