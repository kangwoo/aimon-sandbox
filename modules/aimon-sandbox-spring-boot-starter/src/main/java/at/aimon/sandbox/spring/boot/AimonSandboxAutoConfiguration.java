package at.aimon.sandbox.spring.boot;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import at.aimon.core.agent.session.SessionLifecycleListener;
import at.aimon.core.agent.session.store.SessionRecordStore;
import at.aimon.core.environment.ExecutionEnvironmentProvider;
import at.aimon.sandbox.SandboxAdministration;
import at.aimon.sandbox.SandboxWorkspaces;
import at.aimon.sandbox.WorkspaceSandbox;
import at.aimon.sandbox.binding.SandboxBindingPolicy;
import at.aimon.sandbox.binding.SandboxTenantResolver;
import at.aimon.sandbox.binding.SessionOwnerLookup;
import at.aimon.sandbox.opensandbox.DockerVolumeReclaimer;
import at.aimon.sandbox.opensandbox.KubernetesVolumeReclaimer;
import at.aimon.sandbox.opensandbox.OpenSandboxProvider;
import at.aimon.sandbox.opensandbox.OpenSandboxProviderConfig;
import at.aimon.sandbox.opensandbox.VolumeReclaimer;
import at.aimon.sandbox.provider.HostPort;
import at.aimon.sandbox.provider.SandboxProvider;
import at.aimon.sandbox.workspace.SandboxAdmission;
import at.aimon.sandbox.workspace.SandboxEventListener;
import at.aimon.sandbox.workspace.SandboxJanitor;
import at.aimon.sandbox.workspace.SandboxWorkspaceStore;
import at.aimon.sandbox.workspace.SessionOptionsStore;

/**
 * The workspace sandbox for a Spring Boot application (docs/guide/aimon-core-integration.md §2.3): the settings from
 * {@code aimon.sandbox.*}, a {@link SandboxProvider} — the application's bean, else OpenSandbox from
 * {@code aimon.sandbox.opensandbox.*} — and every SPI bean the application defines: {@link SandboxTenantResolver},
 * {@link SessionOwnerLookup}, {@link SessionRecordStore}, {@link SandboxWorkspaceStore}, {@link SessionOptionsStore},
 * {@link SandboxAdmission}, {@link SandboxBindingPolicy}, a {@link SandboxJanitor.Gate} and every
 * {@link SandboxEventListener}.
 *
 * <p>
 * It exposes what aimon-core's starter picks up — the {@link ExecutionEnvironmentProvider} every runtime shares and the
 * {@link SessionLifecycleListener} its session router registers — and {@link SandboxWorkspaces} and
 * {@link SandboxAdministration} for the application. It starts the janitor once the application is ready
 * ({@code aimon.sandbox.janitor.enabled}), and makes aimon-core's stack ({@code aimonStack}) close before the sandbox.
 *
 * <p>
 * The assembly and the management beans back off when the application defines its own; the
 * {@link SessionLifecycleListener} and the janitor starter are always added, and the stack ordering applies only to a
 * sandbox bean named {@value #WORKSPACE_SANDBOX_BEAN}. With the starter on the classpath and no provider, the start
 * fails rather than leaving agents on the host. Turn the whole of it off with {@code aimon.sandbox.enabled=false}.
 */
@AutoConfiguration(beforeName = "at.aimon.spring.boot.autoconfigure.AimonAutoConfiguration")
@ConditionalOnClass(WorkspaceSandbox.class)
@ConditionalOnProperty(prefix = "aimon.sandbox", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(AimonSandboxProperties.class)
public class AimonSandboxAutoConfiguration {

    /** The bean name aimon-core's stack is made to depend on, so it closes first. */
    public static final String WORKSPACE_SANDBOX_BEAN = "workspaceSandbox";

    /** aimon-core's starter's stack bean. */
    static final String AIMON_STACK_BEAN = "aimonStack";

    /**
     * The OpenSandbox provider from {@code aimon.sandbox.opensandbox.*}: when its module is on the classpath, its
     * endpoint is set and the application has no provider of its own. Spring closes it after the sandbox, which
     * depends on it.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(OpenSandboxProvider.class)
    @ConditionalOnProperty(prefix = "aimon.sandbox.opensandbox", name = "endpoint")
    static class OpenSandboxConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(SandboxProvider.class)
        OpenSandboxProvider openSandboxProvider(AimonSandboxProperties properties,
                ObjectProvider<OpenSandboxConfigCustomizer> customizers) {
            return new OpenSandboxProvider(openSandboxConfig(properties.getOpensandbox(), customizers));
        }

        static OpenSandboxProviderConfig openSandboxConfig(AimonSandboxProperties.OpenSandbox p,
                ObjectProvider<OpenSandboxConfigCustomizer> customizers) {
            final OpenSandboxProviderConfig.Builder builder = OpenSandboxProviderConfig.builder()
                    .endpoint(p.getEndpoint());
            if (p.getApiKey() != null) {
                final String apiKey = p.getApiKey();
                builder.apiKey(() -> apiKey);
            }
            set(p.getRuntime(), v -> builder.runtime(constant(OpenSandboxProviderConfig.Runtime.class, v)));
            set(p.getMaxExpiry(), builder::maxExpiry);
            set(p.getEgressEnforcement(),
                    v -> builder.egressEnforcement(constant(OpenSandboxProviderConfig.EgressEnforcement.class, v)));
            set(p.getNetworkIsolation(),
                    v -> builder.networkIsolation(constant(OpenSandboxProviderConfig.Declaration.class, v)));
            set(p.getHardenedSecurityContext(),
                    v -> builder.hardenedSecurityContext(constant(OpenSandboxProviderConfig.Declaration.class, v)));
            if (p.getRuntimeClass() != null) {
                builder.runtimeClass(OpenSandboxProviderConfig.RuntimeClass.of(p.getRuntimeClass(),
                        constant(OpenSandboxProviderConfig.RuntimeKind.class,
                                p.getRuntimeClassKind() != null ? p.getRuntimeClassKind() : "other")));
            }
            set(p.getControlPlaneProbes(), v -> builder.controlPlaneProbes(v.stream().map(HostPort::parse).toList()));
            set(p.getUseServerProxy(), builder::useServerProxy);
            set(p.getRequestTimeout(), builder::requestTimeout);
            set(p.getCreateTimeout(), builder::createTimeout);
            if (p.getRetryMaxAttempts() != null || p.getRetryBackoff() != null) {
                if (p.getRetryMaxAttempts() == null || p.getRetryBackoff() == null) {
                    throw new IllegalArgumentException(
                            "aimon.sandbox.opensandbox.retry-max-attempts and " + "retry-backoff are set together");
                }
                builder.retry(p.getRetryMaxAttempts(), p.getRetryBackoff());
            }
            set(p.getMaxConcurrentCalls(), builder::maxConcurrentCalls);
            set(p.getEntrypoint(), builder::entrypoint);
            if (p.getDefaultCpu() != null || p.getDefaultMemory() != null) {
                if (p.getDefaultCpu() == null || p.getDefaultMemory() == null) {
                    throw new IllegalArgumentException(
                            "aimon.sandbox.opensandbox.default-cpu and default-memory are " + "set together");
                }
                builder.defaultResources(p.getDefaultCpu(), p.getDefaultMemory());
            }
            final AimonSandboxProperties.Volume volume = p.getVolume();
            if (volume.getStorageClass() != null || volume.getStorage() != null || volume.getAccessMode() != null) {
                builder.volumeClaim(volume.getStorageClass(), volume.getStorage(),
                        volume.getAccessMode() == null
                                ? null
                                : constant(OpenSandboxProviderConfig.VolumeAccessMode.class, volume.getAccessMode()));
            }
            if (volume.getReclaimer() != null) {
                builder.volumeReclaimer(reclaimer(volume));
            }
            customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
            return builder.build();
        }

        private static VolumeReclaimer reclaimer(AimonSandboxProperties.Volume volume) {
            switch (volume.getReclaimer().strip().toLowerCase(Locale.ROOT)) {
                case "kubernetes" :
                    if (volume.getNamespace() == null) {
                        throw new IllegalArgumentException("aimon.sandbox.opensandbox.volume.reclaimer=kubernetes "
                                + "needs aimon.sandbox.opensandbox.volume.namespace");
                    }
                    return KubernetesVolumeReclaimer.inCluster(volume.getNamespace());
                case "docker" :
                    if (volume.getDockerEndpoint() == null) {
                        throw new IllegalArgumentException("aimon.sandbox.opensandbox.volume.reclaimer=docker needs "
                                + "aimon.sandbox.opensandbox.volume.docker-endpoint");
                    }
                    return DockerVolumeReclaimer.builder().endpoint(volume.getDockerEndpoint()).build();
                default :
                    throw new IllegalArgumentException("aimon.sandbox.opensandbox.volume.reclaimer '"
                            + volume.getReclaimer() + "' is neither kubernetes nor docker");
            }
        }
    }

    /**
     * @param properties
     *            {@code aimon.sandbox.*}
     * @param providers
     *            the application's provider, or the OpenSandbox one; none fails the start
     * @param beans
     *            where the application's SPI beans are looked up, each optional
     * @return the assembly; Spring closes it before the provider and, with
     *         {@link #aimonStackClosesBeforeTheSandbox}, after aimon-core's stack
     */
    @Bean(name = WORKSPACE_SANDBOX_BEAN, destroyMethod = "close")
    @ConditionalOnMissingBean
    WorkspaceSandbox workspaceSandbox(AimonSandboxProperties properties, ObjectProvider<SandboxProvider> providers,
            ListableBeanFactory beans) {
        // Never back off silently: without the sandbox, aimon-core's starter falls back to its local environment and
        // the agent's commands run on the host. A misspelt endpoint key must fail the start, not disable isolation.
        final SandboxProvider provider = providers.getIfAvailable();
        if (provider == null) {
            throw new IllegalStateException("aimon-sandbox-spring-boot-starter is on the classpath but no sandbox "
                    + "provider is configured: define a SandboxProvider bean, or set "
                    + "aimon.sandbox.opensandbox.endpoint "
                    + "with aimon-sandbox-opensandbox on the classpath; set aimon.sandbox.enabled=false to run without "
                    + "the sandbox");
        }
        final WorkspaceSandbox.Builder builder = WorkspaceSandbox.builder().settings(properties.toSettings())
                .provider(provider).ownProvider(false);
        // getIfAvailable, not ifUnique: two candidates without a @Primary fail the start instead of being ignored —
        // two stores silently replaced by an in-memory one would split the records between nodes.
        set(beans.getBeanProvider(SandboxTenantResolver.class).getIfAvailable(), builder::tenantResolver);
        set(beans.getBeanProvider(SessionOwnerLookup.class).getIfAvailable(), builder::sessionOwnerLookup);
        // Looked up by name now and fetched on first use: the session store may depend on beans built after this one.
        if (beans.getBeanNamesForType(SessionRecordStore.class, true, false).length > 0) {
            builder.sessionRecords(() -> beans.getBean(SessionRecordStore.class));
        }
        set(beans.getBeanProvider(SandboxWorkspaceStore.class).getIfAvailable(), builder::store);
        set(beans.getBeanProvider(SessionOptionsStore.class).getIfAvailable(), builder::sessionOptionsStore);
        set(beans.getBeanProvider(SandboxAdmission.class).getIfAvailable(), builder::admission);
        set(beans.getBeanProvider(SandboxBindingPolicy.class).getIfAvailable(), builder::bindingPolicy);
        set(beans.getBeanProvider(SandboxJanitor.Gate.class).getIfAvailable(), builder::janitorGate);
        final List<SandboxEventListener> all = beans.getBeanProvider(SandboxEventListener.class).orderedStream()
                .toList();
        if (!all.isEmpty()) {
            builder.eventListener(event -> all.forEach(listener -> listener.onEvent(event)));
        }
        beans.getBeanProvider(WorkspaceSandboxCustomizer.class).orderedStream()
                .forEach(customizer -> customizer.customize(builder));
        return builder.build();
    }

    /**
     * @param sandbox
     *            the assembly
     * @return the environment provider aimon-core's starter shares across every runtime
     */
    @Bean
    @ConditionalOnBean(WorkspaceSandbox.class)
    @ConditionalOnMissingBean(ExecutionEnvironmentProvider.class)
    ExecutionEnvironmentProvider sandboxExecutionEnvironmentProvider(WorkspaceSandbox sandbox) {
        return sandbox.environmentProvider();
    }

    /**
     * @param sandbox
     *            the assembly
     * @return the listener aimon-core's session router registers, which drops a deleted session's sandbox state
     */
    @Bean
    @ConditionalOnBean(WorkspaceSandbox.class)
    SessionLifecycleListener sandboxSessionLifecycleListener(WorkspaceSandbox sandbox) {
        return sandbox.sessionLifecycleListener();
    }

    /**
     * @param sandbox
     *            the assembly
     * @return the owner-facing management
     */
    @Bean
    @ConditionalOnBean(WorkspaceSandbox.class)
    @ConditionalOnMissingBean
    SandboxWorkspaces sandboxWorkspaces(WorkspaceSandbox sandbox) {
        return sandbox.workspaces();
    }

    /**
     * @param sandbox
     *            the assembly
     * @return the operator surface; it checks no owner — expose it only behind the application's operator
     *         authorization
     */
    @Bean
    @ConditionalOnBean(WorkspaceSandbox.class)
    @ConditionalOnMissingBean
    SandboxAdministration sandboxAdministration(WorkspaceSandbox sandbox) {
        return SandboxAdministration.of(sandbox);
    }

    /**
     * Starts the janitor once the application is ready, not while the context refreshes: its first pass may read the
     * session store through aimon-core's stack.
     *
     * @param sandbox
     *            the assembly
     * @return the listener
     */
    @Bean
    @ConditionalOnBean(WorkspaceSandbox.class)
    @ConditionalOnProperty(prefix = "aimon.sandbox.janitor", name = "enabled", matchIfMissing = true)
    ApplicationListener<ApplicationReadyEvent> sandboxJanitorStarter(WorkspaceSandbox sandbox) {
        return event -> sandbox.janitor().start();
    }

    /**
     * Makes aimon-core's stack depend on the sandbox, so it is created after it and closed before it: aimon-core's
     * starter takes the environment provider through an {@code ObjectProvider}, so Spring does not see the edge on its
     * own. Absent stack (core's starter off, or a stack of another name): nothing to do.
     *
     * @return the post-processor
     */
    @Bean
    static BeanFactoryPostProcessor aimonStackClosesBeforeTheSandbox() {
        return beanFactory -> {
            if (!beanFactory.containsBeanDefinition(AIMON_STACK_BEAN)
                    || !beanFactory.containsBeanDefinition(WORKSPACE_SANDBOX_BEAN)) {
                return;
            }
            final BeanDefinition stack = beanFactory.getBeanDefinition(AIMON_STACK_BEAN);
            final String[] dependsOn = stack.getDependsOn() == null ? new String[0] : stack.getDependsOn();
            if (Arrays.asList(dependsOn).contains(WORKSPACE_SANDBOX_BEAN)) {
                return;
            }
            final String[] extended = Arrays.copyOf(dependsOn, dependsOn.length + 1);
            extended[dependsOn.length] = WORKSPACE_SANDBOX_BEAN;
            stack.setDependsOn(extended);
        };
    }

    private static <T> void set(T value, Consumer<T> setter) {
        if (value != null) {
            setter.accept(value);
        }
    }

    /** {@code dns-nft}, {@code dns+nft}, {@code DNS_NFT} → {@code DNS_NFT}. */
    static <E extends Enum<E>> E constant(Class<E> type, String value) {
        final String normalized = value.strip().toUpperCase(Locale.ROOT).replace('-', '_').replace('+', '_');
        try {
            return Enum.valueOf(type, normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("'" + value + "' is not one of "
                    + Arrays.toString(type.getEnumConstants()).toLowerCase(Locale.ROOT).replace('_', '-'), e);
        }
    }
}
