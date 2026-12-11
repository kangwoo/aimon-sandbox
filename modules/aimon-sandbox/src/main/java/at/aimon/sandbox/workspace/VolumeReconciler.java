package at.aimon.sandbox.workspace;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import at.aimon.sandbox.provider.ProviderVolume;
import at.aimon.sandbox.provider.SandboxLabels;
import at.aimon.sandbox.provider.SharedVolumes;
import at.aimon.sandbox.provider.VolumeInUseException;
import at.aimon.sandbox.provider.VolumeRef;

/**
 * The janitor's volume reconciliation (docs/design/workspace-sandbox-lifecycle.md §6.3): every workspace volume of this
 * deployment that no record names — a volume whose delete at close or purge failed, one left by a failed create of a
 * workspace since purged, one whose record a restart of the in-memory store lost — is deleted once it has been seen
 * unmounted and unnamed for {@code orphanGrace}.
 *
 * <p>
 * The order is the sandbox reconciliation's: the store is scanned to the end first, then the provider listed. A record
 * names its volume before the first sandbox that creates it ({@code SandboxWorkspaceManager.assignVolume}), so a
 * volume listed after a scan that missed its name is older than that scan's record of it — and the store is scanned
 * again right before any delete, so a volume named meanwhile is kept. A volume whose name does not carry this
 * deployment's prefix is never touched. Safe on every node at once: a delete is idempotent.
 */
final class VolumeReconciler {

    private static final Logger log = LoggerFactory.getLogger(VolumeReconciler.class);

    private final SandboxWorkspaceManager manager;
    /** When this node first saw each unnamed volume: volumes carry no creation time it could trust. */
    private final Map<VolumeRef, Instant> firstSeen = new HashMap<>();

    VolumeReconciler(SandboxWorkspaceManager manager) {
        this.manager = manager;
    }

    synchronized void reconcile(Instant now) {
        final Optional<SharedVolumes> volumes = manager.provider().sharedVolumes();
        if (volumes.isEmpty()) {
            return;
        }
        final String prefix = SandboxLabels.volumePrefix(manager.settings().deployment());
        final Set<VolumeRef> named;
        final List<ProviderVolume> listed;
        try {
            named = named();
            listed = volumes.get().list(Map.of(SandboxLabels.DEPLOYMENT, manager.settings().deployment()));
        } catch (RuntimeException e) {
            log.warn("Volume reconciliation skipped this pass: {}", e.getMessage());
            return;
        }
        final List<VolumeRef> due = new ArrayList<>();
        final Set<VolumeRef> unnamed = new HashSet<>();
        for (ProviderVolume volume : listed) {
            final VolumeRef ref = volume.ref();
            if (!ref.name().startsWith(prefix) || named.contains(ref) || volume.mounted()) {
                continue;
            }
            unnamed.add(ref);
            final Instant seen = firstSeen.computeIfAbsent(ref, r -> now);
            if (!Duration.between(seen, now).minus(manager.settings().orphanGrace()).isNegative()) {
                due.add(ref);
            }
        }
        firstSeen.keySet().retainAll(unnamed);
        if (due.isEmpty()) {
            return;
        }
        final Set<VolumeRef> namedNow;
        try {
            namedNow = named();
        } catch (RuntimeException e) {
            log.warn("Volume reconciliation skipped its deletes: {}", e.getMessage());
            return;
        }
        for (VolumeRef ref : due) {
            if (namedNow.contains(ref)) {
                continue;
            }
            try {
                volumes.get().delete(ref);
                firstSeen.remove(ref);
                log.info("Deleted workspace volume {}: no record names it", ref);
            } catch (VolumeInUseException e) {
                log.debug("Workspace volume {} is mounted again; kept", ref);
            } catch (RuntimeException e) {
                log.warn("Deleting workspace volume {} failed; retried next pass: {}", ref, e.getMessage());
            }
        }
    }

    /** Every volume a record names: its own, and those it keeps of earlier incarnations. */
    private Set<VolumeRef> named() {
        final Set<VolumeRef> named = new HashSet<>();
        WorkspaceScan scan = WorkspaceScan.builder().build();
        while (true) {
            final List<SandboxWorkspace> page = manager.store().scan(scan);
            for (SandboxWorkspace record : page) {
                record.sharedVolume().ifPresent(named::add);
                record.retainedVolumes().forEach(retained -> named.add(retained.volume()));
            }
            if (page.size() < scan.limit()) {
                return named;
            }
            scan = scan.next(page.get(page.size() - 1).id());
        }
    }
}
