package at.aimon.sandbox.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import at.aimon.core.agent.session.SessionId;
import at.aimon.core.base.Principal;
import at.aimon.sandbox.testkit.SandboxTestRecords;

/** {@link SandboxRecordCodec} (docs/design/workspace-sandbox-domain.md §4.5). */
class SandboxRecordCodecTest {

    @Test
    @DisplayName("every field of both records round-trips; the version is the store's, not the body's")
    void everyFieldRoundTrips() {
        final SandboxWorkspace workspace = SandboxTestRecords.everyField("wsm:x").toBuilder().version(3).build();
        final SessionSandboxOptions options = SandboxTestRecords.everyField(SessionId.of("s")).toBuilder().version(5)
                .build();

        assertThat(SandboxRecordCodec.decodeWorkspace(SandboxRecordCodec.encodeWorkspace(workspace), 3))
                .isEqualTo(workspace);
        assertThat(SandboxRecordCodec.decodeSessionOptions(SandboxRecordCodec.encodeSessionOptions(options), 5))
                .isEqualTo(options);
        assertThat(SandboxRecordCodec.encodeWorkspace(workspace)).doesNotContain("\"version\"");
        assertThat(SandboxRecordCodec.decodeWorkspace(SandboxRecordCodec.encodeWorkspace(workspace), 9).version())
                .isEqualTo(9);
    }

    @Test
    @DisplayName("a minimal record round-trips with nothing it lacks invented")
    void aMinimalRecordRoundTrips() {
        final Instant t = Instant.parse("2026-01-01T00:00:00.123456789Z");
        final SandboxWorkspace minimal = SandboxWorkspace.builder().id(SandboxWorkspaceId.of("ws:s"))
                .owner(WorkspaceOwner.anonymous(TenantId.DEFAULT)).incarnation("abcd1234").createdAt(t)
                .lastActivityAt(t).version(1).build();

        assertThat(SandboxRecordCodec.decodeWorkspace(SandboxRecordCodec.encodeWorkspace(minimal), 1))
                .isEqualTo(minimal);
    }

    @Test
    @DisplayName("a body written before the managed fields existed reads as a DERIVED record without them")
    void anEarlierBodyReadsWithDefaults() {
        final String earlier = "{\"format\":1,\"id\":\"ws:s\",\"owner\":{\"tenant\":\"t\",\"principal\":\"USER:a\"},"
                + "\"state\":\"OPEN\",\"incarnation\":\"abcd1234\",\"createdAt\":\"2026-01-01T00:00:00Z\","
                + "\"lastActivityAt\":\"2026-01-01T00:00:00Z\"}";

        final SandboxWorkspace read = SandboxRecordCodec.decodeWorkspace(earlier, 4);

        assertThat(read.origin()).isEqualTo(WorkspaceOrigin.DERIVED);
        assertThat(read.name()).isEmpty();
        assertThat(read.externalRef()).isEmpty();
        assertThat(read.slots()).isEmpty();
        assertThat(read.quota()).isEqualTo(WorkspaceQuota.defaults());
        assertThat(read.owner()).isEqualTo(WorkspaceOwner.of(TenantId.of("t"), Principal.user("a")));
    }

    @Test
    @DisplayName("a later format or an unknown field is refused rather than dropped on the next write")
    void whatItCannotFullyReadIsRefused() {
        final String body = SandboxRecordCodec.encodeWorkspace(SandboxTestRecords.everyField("wsm:x"));

        assertThatThrownBy(() -> SandboxRecordCodec.decodeWorkspace(body.replace("\"format\":1", "\"format\":2"), 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("newer release");
        assertThatThrownBy(() -> SandboxRecordCodec
                .decodeWorkspace(body.replace("{\"format\":1", "{\"format\":1,\"labels\":{}"), 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'labels'");
        assertThatThrownBy(() -> SandboxRecordCodec
                .decodeWorkspace(body.replace("\"seeded\":true", "\"seeded\":true,\"pausedAt\":null"), 1))
                .as("in a nested object too").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SandboxRecordCodec.decodeWorkspace("not json", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SandboxRecordCodec.decodeWorkspace("{\"id\":\"ws:s\"}", 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("format");
        assertThatThrownBy(() -> SandboxRecordCodec.decodeSessionOptions(body, 1))
                .as("a workspace body is not a session options body").isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("every unreadable body is an IllegalArgumentException: trailing data, a bad instant, a bad reference")
    void unreadableBodiesAreOneExceptionType() {
        final String body = SandboxRecordCodec.encodeWorkspace(SandboxTestRecords.everyField("wsm:x"));

        assertThatThrownBy(() -> SandboxRecordCodec.decodeWorkspace(body + "{}", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SandboxRecordCodec
                .decodeWorkspace(body.replaceFirst("\"createdAt\":\"[^\"]+\"", "\"createdAt\":\"yesterday\""), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SandboxRecordCodec
                .decodeWorkspace(body.replace("\"externalRef\":\"host-row-42\"", "\"externalRef\":\" \""), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
