package at.aimon.sandbox.spring.boot;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.springframework.boot.context.properties.ConfigurationProperties;

import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.binding.UnattachedRule;
import at.aimon.sandbox.profile.SandboxProfile;
import at.aimon.sandbox.profile.SharedAccess;
import at.aimon.sandbox.provider.Capability;
import at.aimon.sandbox.provider.ResourceSpec;
import at.aimon.sandbox.workspace.WorkspaceQuota;

/**
 * {@code aimon.sandbox.*} — the keys of docs/design/workspace-sandbox-configuration.md §2.3, one per builder method of
 * {@link SandboxSettings} and {@link SandboxProfile} ({@code provision-timeout} → {@code provisionTimeout(...)}). A key
 * left out leaves the library's default: nothing here has a default of its own, so the defaults stay where the
 * configuration document lists them. The provider's keys are under {@code aimon.sandbox.opensandbox}.
 *
 * <pre>{@code
 * aimon:
 *   sandbox:
 *     deployment: acme-prod
 *     require-principal: true
 *     default-profile: standard
 *     profiles:
 *       standard:
 *         image: ghcr.io/kangwoo/aimon-sandbox-runtime:1
 *         egress: [github.com]
 *         terminate-after: 2h
 *     opensandbox:
 *       endpoint: http://opensandbox-server.opensandbox-system.svc
 *       api-key: ${OPEN_SANDBOX_API_KEY}
 *       runtime: kubernetes
 *       max-expiry: 24h
 * }</pre>
 */
@ConfigurationProperties(prefix = "aimon.sandbox")
public class AimonSandboxProperties {

    /** Whether to assemble the workspace sandbox at all. */
    private boolean enabled = true;

    /** The name of the set of nodes sharing one store: the scope of labels and of the janitor. Required. */
    private String deployment;
    /** This node's id; by default {@code {hostname}-{uuid}}, drawn anew in every JVM. */
    private String nodeId;
    /** Only USER and GROUP principals (and the allowed system principals) use a sandbox. */
    private Boolean requirePrincipal;
    /** The deployment's default access mode of a workspace. */
    private SandboxSettings.WorkspaceAccess workspaceAccess;
    /** SYSTEM and SERVICE principal ids allowed to use a sandbox. */
    private Set<String> allowedSystemPrincipals;
    /** The floor of the unattached rule: {@code per-session} or {@code reject}. */
    private UnattachedRule unattached;
    /** Whether a managed workspace may be created with {@code access: tenant} in a {@code principal} deployment. */
    private Boolean allowSharedWorkspaces;
    /** How many managed workspaces one owner may hold; {@code -1} for no limit. */
    private Integer maxManagedPerOwner;
    /** The profile a slot gets when its binding requires none. Required. */
    private String defaultProfile;
    /** The profiles, by name. */
    private Map<String, Profile> profiles = new LinkedHashMap<>();

    private Duration provisionTimeout;
    private Duration failureBackoff;
    private Duration maxFailureBackoff;
    private Duration activityWriteInterval;
    private Integer casRetries;
    private Duration closeWait;
    private Duration closeResumeAfter;
    private Duration closedRetention;
    private Duration closeAfter;
    private Duration execShellIdle;
    private Duration shellLockWait;
    private Duration janitorInterval;
    private Duration orphanGrace;
    private Duration lostConfirmAfter;

    private final Admission admission = new Admission();
    private final Quota quota = new Quota();
    private final Janitor janitor = new Janitor();
    private final OpenSandbox opensandbox = new OpenSandbox();

    /** @return the settings these properties describe, on top of the library's defaults */
    public SandboxSettings toSettings() {
        final SandboxSettings.Builder builder = SandboxSettings.builder();
        set(deployment, builder::deployment);
        set(nodeId, builder::nodeId);
        set(requirePrincipal, builder::requirePrincipal);
        set(workspaceAccess, builder::workspaceAccess);
        set(allowedSystemPrincipals, builder::allowedSystemPrincipals);
        set(unattached, builder::unattached);
        set(allowSharedWorkspaces, builder::allowSharedWorkspaces);
        set(maxManagedPerOwner, builder::maxManagedPerOwner);
        set(defaultProfile, builder::defaultProfile);
        set(provisionTimeout, builder::provisionTimeout);
        set(failureBackoff, builder::failureBackoff);
        set(maxFailureBackoff, builder::maxFailureBackoff);
        set(activityWriteInterval, builder::activityWriteInterval);
        set(casRetries, builder::casRetries);
        set(closeWait, builder::closeWait);
        set(closeResumeAfter, builder::closeResumeAfter);
        set(closedRetention, builder::closedRetention);
        set(closeAfter, builder::closeAfter);
        set(execShellIdle, builder::execShellIdle);
        set(shellLockWait, builder::shellLockWait);
        set(janitorInterval, builder::janitorInterval);
        set(orphanGrace, builder::orphanGrace);
        set(lostConfirmAfter, builder::lostConfirmAfter);
        set(admission.maxRunningPerTenant, builder::maxRunningPerTenant);
        if (quota.isSet()) {
            final WorkspaceQuota defaults = WorkspaceQuota.defaults();
            builder.quota(WorkspaceQuota.of(quota.maxSlots != null ? quota.maxSlots : defaults.maxSlots(),
                    quota.maxRunning != null ? quota.maxRunning : defaults.maxRunning(), quota.maxCpu,
                    quota.maxMemory));
        }
        builder.profiles(toProfiles());
        return builder.build();
    }

    /** @return the profiles, in the order they were declared */
    public List<SandboxProfile> toProfiles() {
        final List<SandboxProfile> list = new ArrayList<>();
        profiles.forEach((name, profile) -> list.add(profile.toProfile(name)));
        return list;
    }

    private static <T> void set(T value, Consumer<T> setter) {
        if (value != null) {
            setter.accept(value);
        }
    }

    /** One profile, {@code aimon.sandbox.profiles.{name}.*}. */
    public static class Profile {
        /** The sandbox image. */
        private String image;
        /** The declared platform: {@code linux} by default. */
        private String platform;
        private String osVersion;
        private String shellName;
        private String cpu;
        private String memory;
        private String disk;
        private Integer pids;
        private String runtimeClass;
        /** The egress allow-list. Absent: no policy required; empty: everything blocked. */
        private List<String> egress;
        private List<String> credentials;
        private Map<String, String> env;
        /** How long a slot may go without activity before its sandbox ends. Required. */
        private Duration terminateAfter;
        private Duration pauseAfter;
        private Duration backgroundHeartbeatLimit;
        private Duration backgroundCommandTimeout;
        private SharedAccess sharedAccess;
        /** Mount the workspace volume at {@code /workspace/repo}: the working tree outlives the sandbox. */
        private Boolean persistentRoot;
        private Set<Capability> insecureAllow;
        private Set<String> runtimes;

        SandboxProfile toProfile(String name) {
            final SandboxProfile.Builder builder = SandboxProfile.builder().name(name);
            set(image, builder::image);
            set(platform, builder::platform);
            set(osVersion, builder::osVersion);
            set(shellName, builder::shellName);
            if (cpu != null || memory != null || disk != null || pids != null) {
                builder.resources(ResourceSpec.of(cpu, memory, disk, pids));
            }
            set(runtimeClass, builder::runtimeClass);
            set(egress, builder::egress);
            set(credentials, builder::credentials);
            set(env, builder::environment);
            set(terminateAfter, builder::terminateAfter);
            set(pauseAfter, builder::pauseAfter);
            set(backgroundHeartbeatLimit, builder::backgroundHeartbeatLimit);
            set(backgroundCommandTimeout, builder::backgroundCommandTimeout);
            set(sharedAccess, builder::sharedAccess);
            set(persistentRoot, builder::persistentRoot);
            set(insecureAllow, builder::insecureAllow);
            set(runtimes, builder::runtimes);
            return builder.build();
        }

        public String getImage() {
            return image;
        }

        public void setImage(String image) {
            this.image = image;
        }

        public String getPlatform() {
            return platform;
        }

        public void setPlatform(String platform) {
            this.platform = platform;
        }

        public String getOsVersion() {
            return osVersion;
        }

        public void setOsVersion(String osVersion) {
            this.osVersion = osVersion;
        }

        public String getShellName() {
            return shellName;
        }

        public void setShellName(String shellName) {
            this.shellName = shellName;
        }

        public String getCpu() {
            return cpu;
        }

        public void setCpu(String cpu) {
            this.cpu = cpu;
        }

        public String getMemory() {
            return memory;
        }

        public void setMemory(String memory) {
            this.memory = memory;
        }

        public String getDisk() {
            return disk;
        }

        public void setDisk(String disk) {
            this.disk = disk;
        }

        public Integer getPids() {
            return pids;
        }

        public void setPids(Integer pids) {
            this.pids = pids;
        }

        public String getRuntimeClass() {
            return runtimeClass;
        }

        public void setRuntimeClass(String runtimeClass) {
            this.runtimeClass = runtimeClass;
        }

        public List<String> getEgress() {
            return egress;
        }

        public void setEgress(List<String> egress) {
            this.egress = egress;
        }

        public List<String> getCredentials() {
            return credentials;
        }

        public void setCredentials(List<String> credentials) {
            this.credentials = credentials;
        }

        public Map<String, String> getEnv() {
            return env;
        }

        public void setEnv(Map<String, String> env) {
            this.env = env;
        }

        public Duration getTerminateAfter() {
            return terminateAfter;
        }

        public void setTerminateAfter(Duration terminateAfter) {
            this.terminateAfter = terminateAfter;
        }

        public Duration getPauseAfter() {
            return pauseAfter;
        }

        public void setPauseAfter(Duration pauseAfter) {
            this.pauseAfter = pauseAfter;
        }

        public Duration getBackgroundHeartbeatLimit() {
            return backgroundHeartbeatLimit;
        }

        public void setBackgroundHeartbeatLimit(Duration backgroundHeartbeatLimit) {
            this.backgroundHeartbeatLimit = backgroundHeartbeatLimit;
        }

        public Duration getBackgroundCommandTimeout() {
            return backgroundCommandTimeout;
        }

        public void setBackgroundCommandTimeout(Duration backgroundCommandTimeout) {
            this.backgroundCommandTimeout = backgroundCommandTimeout;
        }

        public SharedAccess getSharedAccess() {
            return sharedAccess;
        }

        public void setSharedAccess(SharedAccess sharedAccess) {
            this.sharedAccess = sharedAccess;
        }

        public Boolean getPersistentRoot() {
            return persistentRoot;
        }

        public void setPersistentRoot(Boolean persistentRoot) {
            this.persistentRoot = persistentRoot;
        }

        public Set<Capability> getInsecureAllow() {
            return insecureAllow;
        }

        public void setInsecureAllow(Set<Capability> insecureAllow) {
            this.insecureAllow = insecureAllow;
        }

        public Set<String> getRuntimes() {
            return runtimes;
        }

        public void setRuntimes(Set<String> runtimes) {
            this.runtimes = runtimes;
        }
    }

    /** {@code aimon.sandbox.admission.*}: the default admission. */
    public static class Admission {
        /** The default admission's per-tenant limit of running slots; {@code -1} for no limit. */
        private Integer maxRunningPerTenant;

        public Integer getMaxRunningPerTenant() {
            return maxRunningPerTenant;
        }

        public void setMaxRunningPerTenant(Integer maxRunningPerTenant) {
            this.maxRunningPerTenant = maxRunningPerTenant;
        }
    }

    /** {@code aimon.sandbox.quota.*}: the quota copied into every new workspace record. */
    public static class Quota {
        private Integer maxSlots;
        private Integer maxRunning;
        private String maxCpu;
        private String maxMemory;

        boolean isSet() {
            return maxSlots != null || maxRunning != null || maxCpu != null || maxMemory != null;
        }

        public Integer getMaxSlots() {
            return maxSlots;
        }

        public void setMaxSlots(Integer maxSlots) {
            this.maxSlots = maxSlots;
        }

        public Integer getMaxRunning() {
            return maxRunning;
        }

        public void setMaxRunning(Integer maxRunning) {
            this.maxRunning = maxRunning;
        }

        public String getMaxCpu() {
            return maxCpu;
        }

        public void setMaxCpu(String maxCpu) {
            this.maxCpu = maxCpu;
        }

        public String getMaxMemory() {
            return maxMemory;
        }

        public void setMaxMemory(String maxMemory) {
            this.maxMemory = maxMemory;
        }
    }

    /** {@code aimon.sandbox.janitor.*}. */
    public static class Janitor {
        /**
         * Whether this node starts the janitor once the application is ready. Running it on every node is safe
         * (docs/design/workspace-sandbox-lifecycle.md §6.4); turn it off to run it on chosen nodes only.
         */
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /**
     * {@code aimon.sandbox.opensandbox.*}: the OpenSandbox provider, assembled when {@code endpoint} is set, the
     * provider module is on the classpath and the application defines no {@code SandboxProvider} of its own. What
     * holds code — credential definitions with their secret suppliers, a custom volume reclaimer, an API key read from
     * a vault — comes from an {@code OpenSandboxConfigCustomizer} bean.
     */
    public static class OpenSandbox {
        /** The server's endpoint; {@code /v1} is added when missing. */
        private URI endpoint;
        /** The server's API key. */
        private String apiKey;
        /** {@code docker} or {@code kubernetes}: which declarations are legal. */
        private String runtime;
        /** The server's {@code max_sandbox_timeout_seconds}, at least 60 seconds. */
        private Duration maxExpiry;
        /** {@code none}, {@code dns} or {@code dns-nft}: the server's egress mode. */
        private String egressEnforcement;
        /** {@code declared} when the operator put network isolation in place. */
        private String networkIsolation;
        /** {@code declared} when the operator put a hardened security context in place. */
        private String hardenedSecurityContext;
        /** The server's runtime class name, with {@code runtime-class-kind}. */
        private String runtimeClass;
        /** {@code gvisor}, {@code kata} or {@code other}. */
        private String runtimeClassKind;
        /** {@code host:port} pairs the sandbox must not reach; by default the endpoint's and the API server's. */
        private List<String> controlPlaneProbes;
        private Boolean useServerProxy;
        private Duration requestTimeout;
        private Duration createTimeout;
        private Integer retryMaxAttempts;
        private Duration retryBackoff;
        private Integer maxConcurrentCalls;
        private List<String> entrypoint;
        private String defaultCpu;
        private String defaultMemory;
        private final Volume volume = new Volume();

        public Volume getVolume() {
            return volume;
        }

        public URI getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(URI endpoint) {
            this.endpoint = endpoint;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getRuntime() {
            return runtime;
        }

        public void setRuntime(String runtime) {
            this.runtime = runtime;
        }

        public Duration getMaxExpiry() {
            return maxExpiry;
        }

        public void setMaxExpiry(Duration maxExpiry) {
            this.maxExpiry = maxExpiry;
        }

        public String getEgressEnforcement() {
            return egressEnforcement;
        }

        public void setEgressEnforcement(String egressEnforcement) {
            this.egressEnforcement = egressEnforcement;
        }

        public String getNetworkIsolation() {
            return networkIsolation;
        }

        public void setNetworkIsolation(String networkIsolation) {
            this.networkIsolation = networkIsolation;
        }

        public String getHardenedSecurityContext() {
            return hardenedSecurityContext;
        }

        public void setHardenedSecurityContext(String hardenedSecurityContext) {
            this.hardenedSecurityContext = hardenedSecurityContext;
        }

        public String getRuntimeClass() {
            return runtimeClass;
        }

        public void setRuntimeClass(String runtimeClass) {
            this.runtimeClass = runtimeClass;
        }

        public String getRuntimeClassKind() {
            return runtimeClassKind;
        }

        public void setRuntimeClassKind(String runtimeClassKind) {
            this.runtimeClassKind = runtimeClassKind;
        }

        public List<String> getControlPlaneProbes() {
            return controlPlaneProbes;
        }

        public void setControlPlaneProbes(List<String> controlPlaneProbes) {
            this.controlPlaneProbes = controlPlaneProbes;
        }

        public Boolean getUseServerProxy() {
            return useServerProxy;
        }

        public void setUseServerProxy(Boolean useServerProxy) {
            this.useServerProxy = useServerProxy;
        }

        public Duration getRequestTimeout() {
            return requestTimeout;
        }

        public void setRequestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
        }

        public Duration getCreateTimeout() {
            return createTimeout;
        }

        public void setCreateTimeout(Duration createTimeout) {
            this.createTimeout = createTimeout;
        }

        public Integer getRetryMaxAttempts() {
            return retryMaxAttempts;
        }

        public void setRetryMaxAttempts(Integer retryMaxAttempts) {
            this.retryMaxAttempts = retryMaxAttempts;
        }

        public Duration getRetryBackoff() {
            return retryBackoff;
        }

        public void setRetryBackoff(Duration retryBackoff) {
            this.retryBackoff = retryBackoff;
        }

        public Integer getMaxConcurrentCalls() {
            return maxConcurrentCalls;
        }

        public void setMaxConcurrentCalls(Integer maxConcurrentCalls) {
            this.maxConcurrentCalls = maxConcurrentCalls;
        }

        public List<String> getEntrypoint() {
            return entrypoint;
        }

        public void setEntrypoint(List<String> entrypoint) {
            this.entrypoint = entrypoint;
        }

        public String getDefaultCpu() {
            return defaultCpu;
        }

        public void setDefaultCpu(String defaultCpu) {
            this.defaultCpu = defaultCpu;
        }

        public String getDefaultMemory() {
            return defaultMemory;
        }

        public void setDefaultMemory(String defaultMemory) {
            this.defaultMemory = defaultMemory;
        }
    }

    /**
     * {@code aimon.sandbox.opensandbox.volume.*}: how a workspace volume's claim is created, and which built-in
     * reclaimer deletes volumes ({@code kubernetes} in a pod, or {@code docker} over TCP). Without a reclaimer —
     * here or from an {@code OpenSandboxConfigCustomizer} — {@code SHARED_VOLUME} is not advertised, and profiles with
     * {@code persistent-root} or {@code shared-access} refuse to start.
     */
    public static class Volume {
        private String storageClass;
        private String storage;
        /** {@code read-write-once} or {@code read-write-many}. */
        private String accessMode;
        /** {@code kubernetes}, {@code docker} or absent. */
        private String reclaimer;
        /** The namespace the Kubernetes runtime creates sandboxes in. */
        private String namespace;
        /** The Docker Engine API over TCP. */
        private URI dockerEndpoint;

        public String getStorageClass() {
            return storageClass;
        }

        public void setStorageClass(String storageClass) {
            this.storageClass = storageClass;
        }

        public String getStorage() {
            return storage;
        }

        public void setStorage(String storage) {
            this.storage = storage;
        }

        public String getAccessMode() {
            return accessMode;
        }

        public void setAccessMode(String accessMode) {
            this.accessMode = accessMode;
        }

        public String getReclaimer() {
            return reclaimer;
        }

        public void setReclaimer(String reclaimer) {
            this.reclaimer = reclaimer;
        }

        public String getNamespace() {
            return namespace;
        }

        public void setNamespace(String namespace) {
            this.namespace = namespace;
        }

        public URI getDockerEndpoint() {
            return dockerEndpoint;
        }

        public void setDockerEndpoint(URI dockerEndpoint) {
            this.dockerEndpoint = dockerEndpoint;
        }
    }

    // -- accessors ----------------------------------------------------------------------------------------------------

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getDeployment() {
        return deployment;
    }

    public void setDeployment(String deployment) {
        this.deployment = deployment;
    }

    public String getNodeId() {
        return nodeId;
    }

    public void setNodeId(String nodeId) {
        this.nodeId = nodeId;
    }

    public Boolean getRequirePrincipal() {
        return requirePrincipal;
    }

    public void setRequirePrincipal(Boolean requirePrincipal) {
        this.requirePrincipal = requirePrincipal;
    }

    public SandboxSettings.WorkspaceAccess getWorkspaceAccess() {
        return workspaceAccess;
    }

    public void setWorkspaceAccess(SandboxSettings.WorkspaceAccess workspaceAccess) {
        this.workspaceAccess = workspaceAccess;
    }

    public Set<String> getAllowedSystemPrincipals() {
        return allowedSystemPrincipals;
    }

    public void setAllowedSystemPrincipals(Set<String> allowedSystemPrincipals) {
        this.allowedSystemPrincipals = allowedSystemPrincipals == null
                ? null
                : new LinkedHashSet<>(allowedSystemPrincipals);
    }

    public UnattachedRule getUnattached() {
        return unattached;
    }

    public void setUnattached(UnattachedRule unattached) {
        this.unattached = unattached;
    }

    public Boolean getAllowSharedWorkspaces() {
        return allowSharedWorkspaces;
    }

    public void setAllowSharedWorkspaces(Boolean allowSharedWorkspaces) {
        this.allowSharedWorkspaces = allowSharedWorkspaces;
    }

    public Integer getMaxManagedPerOwner() {
        return maxManagedPerOwner;
    }

    public void setMaxManagedPerOwner(Integer maxManagedPerOwner) {
        this.maxManagedPerOwner = maxManagedPerOwner;
    }

    public String getDefaultProfile() {
        return defaultProfile;
    }

    public void setDefaultProfile(String defaultProfile) {
        this.defaultProfile = defaultProfile;
    }

    public Map<String, Profile> getProfiles() {
        return profiles;
    }

    public void setProfiles(Map<String, Profile> profiles) {
        this.profiles = profiles;
    }

    public Duration getProvisionTimeout() {
        return provisionTimeout;
    }

    public void setProvisionTimeout(Duration provisionTimeout) {
        this.provisionTimeout = provisionTimeout;
    }

    public Duration getFailureBackoff() {
        return failureBackoff;
    }

    public void setFailureBackoff(Duration failureBackoff) {
        this.failureBackoff = failureBackoff;
    }

    public Duration getMaxFailureBackoff() {
        return maxFailureBackoff;
    }

    public void setMaxFailureBackoff(Duration maxFailureBackoff) {
        this.maxFailureBackoff = maxFailureBackoff;
    }

    public Duration getActivityWriteInterval() {
        return activityWriteInterval;
    }

    public void setActivityWriteInterval(Duration activityWriteInterval) {
        this.activityWriteInterval = activityWriteInterval;
    }

    public Integer getCasRetries() {
        return casRetries;
    }

    public void setCasRetries(Integer casRetries) {
        this.casRetries = casRetries;
    }

    public Duration getCloseWait() {
        return closeWait;
    }

    public void setCloseWait(Duration closeWait) {
        this.closeWait = closeWait;
    }

    public Duration getCloseResumeAfter() {
        return closeResumeAfter;
    }

    public void setCloseResumeAfter(Duration closeResumeAfter) {
        this.closeResumeAfter = closeResumeAfter;
    }

    public Duration getClosedRetention() {
        return closedRetention;
    }

    public void setClosedRetention(Duration closedRetention) {
        this.closedRetention = closedRetention;
    }

    public Duration getCloseAfter() {
        return closeAfter;
    }

    public void setCloseAfter(Duration closeAfter) {
        this.closeAfter = closeAfter;
    }

    public Duration getExecShellIdle() {
        return execShellIdle;
    }

    public void setExecShellIdle(Duration execShellIdle) {
        this.execShellIdle = execShellIdle;
    }

    public Duration getShellLockWait() {
        return shellLockWait;
    }

    public void setShellLockWait(Duration shellLockWait) {
        this.shellLockWait = shellLockWait;
    }

    public Duration getJanitorInterval() {
        return janitorInterval;
    }

    public void setJanitorInterval(Duration janitorInterval) {
        this.janitorInterval = janitorInterval;
    }

    public Duration getOrphanGrace() {
        return orphanGrace;
    }

    public void setOrphanGrace(Duration orphanGrace) {
        this.orphanGrace = orphanGrace;
    }

    public Duration getLostConfirmAfter() {
        return lostConfirmAfter;
    }

    public void setLostConfirmAfter(Duration lostConfirmAfter) {
        this.lostConfirmAfter = lostConfirmAfter;
    }

    public Admission getAdmission() {
        return admission;
    }

    public Quota getQuota() {
        return quota;
    }

    public Janitor getJanitor() {
        return janitor;
    }

    public OpenSandbox getOpensandbox() {
        return opensandbox;
    }
}
