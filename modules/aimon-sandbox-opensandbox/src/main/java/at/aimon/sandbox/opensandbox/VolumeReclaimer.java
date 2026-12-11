package at.aimon.sandbox.opensandbox;

import at.aimon.sandbox.provider.SharedVolumes;

/**
 * The deletion path of shared volumes, which OpenSandbox does not have (docs/design/workspace-sandbox-opensandbox.md
 * §2, §3.4): the operator supplies one that talks to the Docker volume API or to Kubernetes PVCs. Supplying one
 * advertises {@code SHARED_VOLUME} and becomes {@code sharedVolumes()}; a volume is identified by its name prefix,
 * since OpenSandbox puts no labels on it. Two are built in: {@link KubernetesVolumeReclaimer} for the Kubernetes
 * runtime's
 * PVCs and {@link DockerVolumeReclaimer} for the Docker runtime's named volumes.
 */
public interface VolumeReclaimer extends SharedVolumes {
}
