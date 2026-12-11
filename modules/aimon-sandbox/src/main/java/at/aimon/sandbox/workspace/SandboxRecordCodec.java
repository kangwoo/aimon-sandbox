package at.aimon.sandbox.workspace;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import at.aimon.core.agent.session.SessionId;
import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.binding.UnattachedRule;
import at.aimon.sandbox.provider.ProviderSandboxRef;
import at.aimon.sandbox.provider.VolumeRef;

/**
 * The library's own serialized form of its two store records (docs/design/workspace-sandbox-domain.md §4.5): a host's
 * persistent store keeps the body this returns in one column or document field, plus the version and whatever it
 * filters on in columns of its own, and never maps a record field by hand. A field the library adds later is then
 * kept without any change to the host's store.
 *
 * <pre>{@code
 * // update(id, expectedVersion, next):
 * UPDATE sandbox_workspace SET body = :json, version = :expected + 1, state = :state, owner = :owner, ...
 *  WHERE id = :id AND version = :expected
 * // with :json = SandboxRecordCodec.encodeWorkspace(next); reading it back:
 * SandboxRecordCodec.decodeWorkspace(rs.getString("body"), rs.getLong("version"))
 * }</pre>
 *
 * <p>
 * <b>The body.</b> A JSON object with a {@code format} number ({@value #FORMAT} today) and every field of the record
 * but its CAS version, which the store owns. Instants are ISO-8601 with full precision; absent optional values are
 * left out.
 *
 * <p>
 * <b>Compatibility.</b> Reading accepts every earlier format: a field a body lacks takes the value a record written
 * before that field existed has ({@code origin} reads as {@code DERIVED}, no {@code name}, no {@code externalRef}).
 * Reading refuses a later format and any field it does not know — with {@link IllegalArgumentException} — rather than
 * drop it: a node that read a record without a field would write it back without it. So a release that adds a field
 * raises the format, and a rolling upgrade that mixes it with an older release fails loudly on the records the newer
 * nodes wrote, instead of losing their new fields; upgrade every node of a deployment together.
 */
public final class SandboxRecordCodec {

    /** The format this release writes. */
    public static final int FORMAT = 1;

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final Set<String> WORKSPACE_FIELDS = Set.of("format", "id", "owner", "origin", "name", "profile",
            "access", "externalRef", "state", "incarnation", "sharedVolume", "stateSince", "closeCause",
            "retainVolumeUntil", "retainedVolumes", "slots", "quota", "createdAt", "lastActivityAt");
    private static final Set<String> OWNER_FIELDS = Set.of("tenant", "principal");
    private static final Set<String> RETAINED_FIELDS = Set.of("incarnation", "volume", "until");
    private static final Set<String> QUOTA_FIELDS = Set.of("maxSlots", "maxRunning", "maxCpu", "maxMemory");
    private static final Set<String> SLOT_FIELDS = Set.of("name", "profile", "profileHash", "state", "generation",
            "provisioning", "providerRef", "seeded", "missingSince", "failure", "lastActivityAt", "lastActiveAt",
            "lostAt");
    private static final Set<String> CLAIM_FIELDS = Set.of("since", "nodeId");
    private static final Set<String> REF_FIELDS = Set.of("provider", "sandboxId");
    private static final Set<String> FAILURE_FIELDS = Set.of("at", "kind", "step", "reason", "attempts", "profileHash");
    private static final Set<String> OPTIONS_FIELDS = Set.of("format", "session", "setBy", "workspace", "unattached",
            "lastWorkspaceId", "unannouncedReset", "updatedAt");
    private static final Set<String> RESET_FIELDS = Set.of("workspace", "slot", "at");

    private SandboxRecordCodec() {
    }

    // ---------------------------------------------------------------------------------------------------------------
    // workspace records
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * @param workspace
     *            the record
     * @return its body: every field but the version
     */
    public static String encodeWorkspace(SandboxWorkspace workspace) {
        Objects.requireNonNull(workspace, "workspace must not be null");
        final ObjectNode node = JSON.createObjectNode();
        node.put("format", FORMAT);
        node.put("id", workspace.id().value());
        node.set("owner", owner(workspace.owner()));
        node.put("origin", workspace.origin().name());
        workspace.name().ifPresent(v -> node.put("name", v));
        workspace.profile().ifPresent(v -> node.put("profile", v));
        workspace.access().ifPresent(v -> node.put("access", v.name()));
        workspace.externalRef().ifPresent(v -> node.put("externalRef", v));
        node.put("state", workspace.state().name());
        node.put("incarnation", workspace.incarnation());
        workspace.sharedVolume().ifPresent(v -> node.put("sharedVolume", v.name()));
        workspace.stateSince().ifPresent(v -> node.put("stateSince", v.toString()));
        workspace.closeCause().ifPresent(v -> node.put("closeCause", v.name()));
        workspace.retainVolumeUntil().ifPresent(v -> node.put("retainVolumeUntil", v.toString()));
        final ArrayNode retained = node.putArray("retainedVolumes");
        for (RetainedVolume volume : workspace.retainedVolumes()) {
            retained.addObject().put("incarnation", volume.incarnation()).put("volume", volume.volume().name())
                    .put("until", volume.until().toString());
        }
        final ArrayNode slots = node.putArray("slots");
        workspace.slots().values().forEach(slot -> slots.add(slot(slot)));
        final ObjectNode quota = node.putObject("quota");
        quota.put("maxSlots", workspace.quota().maxSlots()).put("maxRunning", workspace.quota().maxRunning());
        workspace.quota().maxCpu().ifPresent(v -> quota.put("maxCpu", v));
        workspace.quota().maxMemory().ifPresent(v -> quota.put("maxMemory", v));
        node.put("createdAt", workspace.createdAt().toString());
        node.put("lastActivityAt", workspace.lastActivityAt().toString());
        return write(node);
    }

    /**
     * @param body
     *            what {@link #encodeWorkspace} returned, of this format or an earlier one
     * @param version
     *            the CAS version the store holds for it
     * @return the record
     * @throws IllegalArgumentException
     *             for a body that is not one, of a later format, or with a field this release does not know
     */
    public static SandboxWorkspace decodeWorkspace(String body, long version) {
        try {
            return decodeWorkspaceBody(body, version);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            // A malformed instant, a missing nested field, a constructor's own check: every unreadable body is one
            // exception type, so a host store can quarantine the record.
            throw new IllegalArgumentException("unreadable record body: " + e, e);
        }
    }

    private static SandboxWorkspace decodeWorkspaceBody(String body, long version) {
        final ObjectNode node = read(body, WORKSPACE_FIELDS, "workspace record");
        final SandboxWorkspace.Builder builder = SandboxWorkspace.builder().id(SandboxWorkspaceId.of(text(node, "id")))
                .owner(owner(object(node, "owner", OWNER_FIELDS)))
                .origin(optional(node, "origin", WorkspaceOrigin::valueOf, WorkspaceOrigin.DERIVED))
                .name(optional(node, "name", Function.identity(), null))
                .profile(optional(node, "profile", Function.identity(), null))
                .access(optional(node, "access", SandboxSettings.WorkspaceAccess::valueOf, null))
                .externalRef(optional(node, "externalRef", CreateWorkspace::requireExternalRef, null))
                .state(WorkspaceState.valueOf(text(node, "state"))).incarnation(text(node, "incarnation"))
                .sharedVolume(optional(node, "sharedVolume", VolumeRef::of, null))
                .stateSince(optional(node, "stateSince", Instant::parse, null))
                .closeCause(optional(node, "closeCause", CloseCause::valueOf, null))
                .retainVolumeUntil(optional(node, "retainVolumeUntil", Instant::parse, null))
                .createdAt(Instant.parse(text(node, "createdAt")))
                .lastActivityAt(Instant.parse(text(node, "lastActivityAt"))).version(version);
        final List<RetainedVolume> retained = new ArrayList<>();
        for (JsonNode element : array(node, "retainedVolumes")) {
            final ObjectNode volume = checked(element, RETAINED_FIELDS, "retainedVolumes[]");
            retained.add(RetainedVolume.of(text(volume, "incarnation"), VolumeRef.of(text(volume, "volume")),
                    Instant.parse(text(volume, "until"))));
        }
        builder.retainedVolumes(retained);
        final Map<String, SandboxSlot> slots = new LinkedHashMap<>();
        for (JsonNode element : array(node, "slots")) {
            final SandboxSlot slot = slot(checked(element, SLOT_FIELDS, "slots[]"));
            slots.put(slot.name(), slot);
        }
        builder.slots(slots);
        if (node.has("quota")) {
            final ObjectNode quota = object(node, "quota", QUOTA_FIELDS);
            builder.quota(WorkspaceQuota.of(quota.path("maxSlots").asInt(WorkspaceQuota.defaults().maxSlots()),
                    quota.path("maxRunning").asInt(WorkspaceQuota.defaults().maxRunning()),
                    optional(quota, "maxCpu", Function.identity(), null),
                    optional(quota, "maxMemory", Function.identity(), null)));
        }
        return builder.build();
    }

    private static ObjectNode slot(SandboxSlot slot) {
        final ObjectNode node = JSON.createObjectNode();
        node.put("name", slot.name()).put("profile", slot.profile()).put("profileHash", slot.profileHash())
                .put("state", slot.state().name()).put("generation", slot.generation()).put("seeded", slot.seeded());
        slot.provisioning().ifPresent(claim -> node.putObject("provisioning").put("since", claim.since().toString())
                .put("nodeId", claim.nodeId()));
        slot.providerRef().ifPresent(
                ref -> node.putObject("providerRef").put("provider", ref.provider()).put("sandboxId", ref.sandboxId()));
        slot.missingSince().ifPresent(v -> node.put("missingSince", v.toString()));
        slot.failure()
                .ifPresent(failure -> node.putObject("failure").put("at", failure.at().toString())
                        .put("kind", failure.kind().name()).put("step", failure.step()).put("reason", failure.reason())
                        .put("attempts", failure.attempts()).put("profileHash", failure.profileHash()));
        node.put("lastActivityAt", slot.lastActivityAt().toString());
        slot.lastActiveAt().ifPresent(v -> node.put("lastActiveAt", v.toString()));
        slot.lostAt().ifPresent(v -> node.put("lostAt", v.toString()));
        return node;
    }

    private static SandboxSlot slot(ObjectNode node) {
        final SandboxSlot.Builder builder = SandboxSlot.builder().name(text(node, "name"))
                .profile(text(node, "profile")).profileHash(text(node, "profileHash"))
                .state(SlotState.valueOf(text(node, "state"))).generation(node.path("generation").asLong())
                .seeded(node.path("seeded").asBoolean(false))
                .missingSince(optional(node, "missingSince", Instant::parse, null))
                .lastActivityAt(Instant.parse(text(node, "lastActivityAt")))
                .lastActiveAt(optional(node, "lastActiveAt", Instant::parse, null))
                .lostAt(optional(node, "lostAt", Instant::parse, null));
        if (node.has("provisioning")) {
            final ObjectNode claim = object(node, "provisioning", CLAIM_FIELDS);
            builder.provisioning(ProvisioningClaim.of(Instant.parse(text(claim, "since")), text(claim, "nodeId")));
        }
        if (node.has("providerRef")) {
            final ObjectNode ref = object(node, "providerRef", REF_FIELDS);
            builder.providerRef(ProviderSandboxRef.of(text(ref, "provider"), text(ref, "sandboxId")));
        }
        if (node.has("failure")) {
            final ObjectNode failure = object(node, "failure", FAILURE_FIELDS);
            builder.failure(SlotFailure.builder().at(Instant.parse(text(failure, "at")))
                    .kind(SlotFailure.Kind.valueOf(text(failure, "kind"))).step(text(failure, "step"))
                    .reason(text(failure, "reason")).attempts(failure.path("attempts").asInt(1))
                    .profileHash(text(failure, "profileHash")).build());
        }
        return builder.build();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // session options records
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * @param options
     *            the record
     * @return its body: every field but the version
     */
    public static String encodeSessionOptions(SessionSandboxOptions options) {
        Objects.requireNonNull(options, "options must not be null");
        final ObjectNode node = JSON.createObjectNode();
        node.put("format", FORMAT);
        node.put("session", options.session().value());
        node.set("setBy", owner(options.setBy()));
        options.workspace().ifPresent(v -> node.put("workspace", v.value()));
        options.unattached().ifPresent(v -> node.put("unattached", v.name()));
        options.lastWorkspaceId().ifPresent(v -> node.put("lastWorkspaceId", v.value()));
        options.unannouncedReset()
                .ifPresent(reset -> node.putObject("unannouncedReset").put("workspace", reset.workspace().value())
                        .put("slot", reset.slot()).put("at", reset.at().toString()));
        node.put("updatedAt", options.updatedAt().toString());
        return write(node);
    }

    /**
     * @param body
     *            what {@link #encodeSessionOptions} returned, of this format or an earlier one
     * @param version
     *            the CAS version the store holds for it
     * @return the record
     * @throws IllegalArgumentException
     *             for a body that is not one, of a later format, or with a field this release does not know
     */
    public static SessionSandboxOptions decodeSessionOptions(String body, long version) {
        try {
            return decodeSessionOptionsBody(body, version);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            // A malformed instant, a missing nested field, a constructor's own check: every unreadable body is one
            // exception type, so a host store can quarantine the record.
            throw new IllegalArgumentException("unreadable record body: " + e, e);
        }
    }

    private static SessionSandboxOptions decodeSessionOptionsBody(String body, long version) {
        final ObjectNode node = read(body, OPTIONS_FIELDS, "session options record");
        final SessionSandboxOptions.Builder builder = SessionSandboxOptions.builder()
                .session(SessionId.of(text(node, "session"))).setBy(owner(object(node, "setBy", OWNER_FIELDS)))
                .workspace(optional(node, "workspace", SandboxWorkspaceId::of, null))
                .unattached(optional(node, "unattached", UnattachedRule::valueOf, null))
                .lastWorkspaceId(optional(node, "lastWorkspaceId", SandboxWorkspaceId::of, null))
                .updatedAt(Instant.parse(text(node, "updatedAt"))).version(version);
        if (node.has("unannouncedReset")) {
            final ObjectNode reset = object(node, "unannouncedReset", RESET_FIELDS);
            builder.unannouncedReset(UnannouncedReset.of(SandboxWorkspaceId.of(text(reset, "workspace")),
                    text(reset, "slot"), Instant.parse(text(reset, "at"))));
        }
        return builder.build();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------------------------

    private static ObjectNode owner(WorkspaceOwner owner) {
        return JSON.createObjectNode().put("tenant", owner.tenant().value()).put("principal", owner.principal());
    }

    private static WorkspaceOwner owner(ObjectNode node) {
        return WorkspaceOwner.parse(TenantId.of(text(node, "tenant")), text(node, "principal"));
    }

    private static String write(ObjectNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("encoding a record failed", e);
        }
    }

    private static ObjectNode read(String body, Set<String> fields, String what) {
        Objects.requireNonNull(body, "body must not be null");
        final JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not a " + what + ": " + e.getOriginalMessage(), e);
        }
        final ObjectNode node = checked(root, fields, what);
        final int format = node.path("format").asInt(-1);
        if (format < 1) {
            throw new IllegalArgumentException("a " + what + " carries a positive format number");
        }
        if (format > FORMAT) {
            throw new IllegalArgumentException("this " + what + " has format " + format + ", written by a newer "
                    + "release than this one (format " + FORMAT + "); upgrade every node of the deployment together");
        }
        return node;
    }

    private static ObjectNode checked(JsonNode node, Set<String> fields, String what) {
        if (!(node instanceof ObjectNode object)) {
            throw new IllegalArgumentException(what + " is not a JSON object");
        }
        for (Iterator<String> names = object.fieldNames(); names.hasNext();) {
            final String name = names.next();
            if (!fields.contains(name)) {
                throw new IllegalArgumentException(what + " has field '" + name + "', which this release does not "
                        + "know: it was written by a newer release; upgrade every node of the deployment together");
            }
        }
        return object;
    }

    private static ObjectNode object(ObjectNode node, String field, Set<String> fields) {
        return checked(node.get(field), fields, field);
    }

    private static Iterable<JsonNode> array(ObjectNode node, String field) {
        final JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("'" + field + "' is not an array");
        }
        return value;
    }

    private static String text(ObjectNode node, String field) {
        final JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException("a record lacks '" + field + "'");
        }
        return value.textValue();
    }

    private static <T> T optional(ObjectNode node, String field, Function<String, T> parse, T absent) {
        final JsonNode value = node.get(field);
        return value == null || value.isNull() ? absent : parse.apply(value.asText());
    }
}
