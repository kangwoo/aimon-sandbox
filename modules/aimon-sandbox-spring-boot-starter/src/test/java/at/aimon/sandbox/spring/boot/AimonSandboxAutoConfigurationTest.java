package at.aimon.sandbox.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import at.aimon.core.agent.session.SessionLifecycleListener;
import at.aimon.core.environment.ExecutionEnvironmentProvider;
import at.aimon.sandbox.SandboxAdministration;
import at.aimon.sandbox.SandboxSettings;
import at.aimon.sandbox.SandboxWorkspaces;
import at.aimon.sandbox.WorkspaceSandbox;
import at.aimon.sandbox.binding.SandboxTenantResolver;
import at.aimon.sandbox.binding.UnattachedRule;
import at.aimon.sandbox.opensandbox.OpenSandboxProvider;
import at.aimon.sandbox.profile.SandboxProfile;
import at.aimon.sandbox.provider.Capability;
import at.aimon.sandbox.provider.SandboxProvider;
import at.aimon.sandbox.testkit.LocalProcessSandboxProvider;
import at.aimon.sandbox.testkit.SandboxTestProfiles;
import at.aimon.sandbox.workspace.CreateWorkspace;
import at.aimon.sandbox.workspace.SandboxEvent;
import at.aimon.sandbox.workspace.SandboxEventListener;
import at.aimon.sandbox.workspace.TenantId;

/** {@link AimonSandboxAutoConfiguration}: binding {@code aimon.sandbox.*} and wiring the assembly. */
class AimonSandboxAutoConfigurationTest {

    private static final String[] LOCAL = {"aimon.sandbox.deployment=test", "aimon.sandbox.default-profile=standard",
            "aimon.sandbox.profiles.standard.image=local",
            "aimon.sandbox.profiles.standard.platform=" + SandboxTestProfiles.hostPlatform(),
            "aimon.sandbox.profiles.standard.terminate-after=2h",
            "aimon.sandbox.profiles.standard.insecure-allow=hardened-security-context,network-isolation",
            "aimon.sandbox.janitor.enabled=false"};

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AimonSandboxAutoConfiguration.class));

    @Configuration(proxyBeanMethods = false)
    static class LocalProvider {
        @Bean(destroyMethod = "close")
        SandboxProvider localProvider() {
            return LocalProcessSandboxProvider.builder().build();
        }
    }

    @Test
    @DisplayName("with a provider bean the assembly and what aimon-core's starter picks up are defined")
    void theAssemblyIsDefined() {
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(WorkspaceSandbox.class)
                    .hasSingleBean(ExecutionEnvironmentProvider.class).hasSingleBean(SessionLifecycleListener.class)
                    .hasSingleBean(SandboxWorkspaces.class).hasSingleBean(SandboxAdministration.class)
                    .hasBean(AimonSandboxAutoConfiguration.WORKSPACE_SANDBOX_BEAN);
            assertThat(context.getBean(ExecutionEnvironmentProvider.class))
                    .isSameAs(context.getBean(WorkspaceSandbox.class).environmentProvider());
            assertThat(context).doesNotHaveBean("sandboxJanitorStarter");
        });
    }

    @Test
    @DisplayName("every key maps to its builder method; a key left out keeps the library's default")
    void theKeysBind() {
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.provision-timeout=90s", "aimon.sandbox.max-managed-per-owner=-1",
                        "aimon.sandbox.unattached=reject", "aimon.sandbox.workspace-access=tenant",
                        "aimon.sandbox.admission.max-running-per-tenant=4", "aimon.sandbox.quota.max-running=2",
                        "aimon.sandbox.profiles.standard.cpu=2", "aimon.sandbox.profiles.standard.memory=4Gi",
                        "aimon.sandbox.profiles.big.image=local",
                        "aimon.sandbox.profiles.big.platform=" + SandboxTestProfiles.hostPlatform(),
                        "aimon.sandbox.profiles.big.terminate-after=30m",
                        "aimon.sandbox.profiles.big.insecure-allow=hardened-security-context,network-isolation")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    final SandboxSettings settings = context.getBean(WorkspaceSandbox.class).settings();
                    assertThat(settings.provisionTimeout()).isEqualTo(Duration.ofSeconds(90));
                    assertThat(settings.maxManagedPerOwner()).isEqualTo(SandboxSettings.UNLIMITED);
                    assertThat(settings.unattached()).isEqualTo(UnattachedRule.REJECT);
                    assertThat(settings.workspaceAccess()).isEqualTo(SandboxSettings.WorkspaceAccess.TENANT);
                    assertThat(settings.maxRunningPerTenant()).isEqualTo(4);
                    assertThat(settings.quota().maxRunning()).isEqualTo(2);
                    assertThat(settings.quota().maxSlots()).as("the default").isEqualTo(6);
                    assertThat(settings.closeAfter()).as("the default").isEqualTo(Duration.ofHours(24));
                    assertThat(settings.profiles()).extracting(SandboxProfile::name).containsExactly("standard", "big");
                    final SandboxProfile standard = settings.profiles().get(0);
                    assertThat(standard.resources().cpu()).contains("2");
                    assertThat(standard.insecureAllow()).contains(Capability.NETWORK_ISOLATION);
                    assertThat(settings.profiles().get(1).terminateAfter()).contains(Duration.ofMinutes(30));
                });
    }

    @Test
    @DisplayName("SPI beans are used: a tenant resolver satisfies require-principal, every event listener hears")
    void spiBeansAreUsed() {
        final List<SandboxEvent> heard = new ArrayList<>();
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.require-principal=true")
                .withBean(SandboxTenantResolver.class, () -> principal -> TenantId.of("t"))
                .withBean(at.aimon.sandbox.binding.SessionOwnerLookup.class,
                        () -> session -> java.util.Optional.empty())
                .withBean("first", SandboxEventListener.class, () -> heard::add)
                .withBean("second", SandboxEventListener.class, () -> heard::add).run(context -> {
                    assertThat(context).hasNotFailed();
                    context.getBean(SandboxWorkspaces.class).create(CreateWorkspace.named("w"),
                            at.aimon.core.base.Principal.user("alice"));
                    assertThat(heard).filteredOn(e -> e.type() == SandboxEvent.Type.WORKSPACE_CREATED).hasSize(2);
                });
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.require-principal=true").run(context -> assertThat(context)
                        .getFailure().rootCause().hasMessageContaining("needs a SandboxTenantResolver"));
    }

    @Test
    @DisplayName("no provider fails the start — never a silent fall-back to the host; turned off, nothing is assembled")
    void noProviderFailsAndOffBacksOff() {
        runner.withPropertyValues(LOCAL).run(context -> assertThat(context).getFailure()
                .hasStackTraceContaining("no sandbox provider is configured"));
        runner.withPropertyValues(LOCAL).withPropertyValues("aimon.sandbox.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(WorkspaceSandbox.class));
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(WorkspaceSandbox.class));
    }

    @Test
    @DisplayName("an endpoint assembles the OpenSandbox provider, which an application provider replaces")
    void openSandboxFromProperties() {
        final String[] open = {"aimon.sandbox.opensandbox.endpoint=http://opensandbox.invalid",
                "aimon.sandbox.opensandbox.api-key=k", "aimon.sandbox.opensandbox.runtime=kubernetes",
                "aimon.sandbox.opensandbox.max-expiry=24h", "aimon.sandbox.opensandbox.egress-enforcement=dns+nft",
                "aimon.sandbox.opensandbox.network-isolation=declared",
                "aimon.sandbox.opensandbox.hardened-security-context=declared"};
        runner.withPropertyValues(LOCAL).withPropertyValues(open).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(OpenSandboxProvider.class)
                    .hasSingleBean(WorkspaceSandbox.class);
            assertThat(context.getBean(OpenSandboxProvider.class).capabilities().supports(Capability.EGRESS_POLICY))
                    .isTrue();
        });
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL).withPropertyValues(open)
                .run(context -> assertThat(context).doesNotHaveBean(OpenSandboxProvider.class)
                        .hasSingleBean(WorkspaceSandbox.class));
        runner.withPropertyValues(LOCAL).withPropertyValues(open)
                .withPropertyValues("aimon.sandbox.opensandbox.egress-enforcement=sometimes")
                .run(context -> assertThat(context).getFailure().hasStackTraceContaining("dns-nft"));
    }

    @Test
    @DisplayName("aimon-core's stack is made to depend on the sandbox, so it closes first")
    void theStackClosesFirst() {
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withBean("aimonStack", Object.class, Object::new).run(context -> {
                    assertThat(context.getBeanFactory().getBeanDefinition("aimonStack").getDependsOn())
                            .containsExactly(AimonSandboxAutoConfiguration.WORKSPACE_SANDBOX_BEAN);
                });
    }

    @Test
    @DisplayName("the janitor starter is defined unless turned off")
    void theJanitorStarter() {
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.janitor.enabled=true")
                .run(context -> assertThat(context).hasBean("sandboxJanitorStarter"));
    }

    @Test
    @DisplayName("a docker volume reclaimer from properties advertises SHARED_VOLUME, so a persistent root starts")
    void volumesFromProperties() {
        runner.withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.opensandbox.endpoint=http://opensandbox.invalid",
                        "aimon.sandbox.opensandbox.api-key=k", "aimon.sandbox.opensandbox.runtime=docker",
                        "aimon.sandbox.opensandbox.max-expiry=24h", "aimon.sandbox.opensandbox.volume.reclaimer=docker",
                        "aimon.sandbox.opensandbox.volume.docker-endpoint=http://docker-proxy.invalid:2375",
                        "aimon.sandbox.opensandbox.volume.access-mode=read-write-once",
                        "aimon.sandbox.profiles.standard.persistent-root=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(OpenSandboxProvider.class).capabilities()
                            .supports(Capability.SHARED_VOLUME)).isTrue();
                    assertThat(context.getBean(WorkspaceSandbox.class).settings().profiles().get(0).persistentRoot())
                            .isTrue();
                });
        runner.withPropertyValues(LOCAL)
                .withPropertyValues("aimon.sandbox.opensandbox.endpoint=http://opensandbox.invalid",
                        "aimon.sandbox.opensandbox.api-key=k", "aimon.sandbox.opensandbox.runtime=docker",
                        "aimon.sandbox.opensandbox.max-expiry=24h",
                        "aimon.sandbox.profiles.standard.persistent-root=true")
                .run(context -> assertThat(context).getFailure().hasStackTraceContaining("SHARED_VOLUME"));
    }

    @Test
    @DisplayName("two candidates for one SPI without a @Primary fail the start instead of being ignored")
    void ambiguousSpiBeansFail() {
        runner.withUserConfiguration(LocalProvider.class).withPropertyValues(LOCAL)
                .withBean("storeA", at.aimon.sandbox.workspace.SandboxWorkspaceStore.class,
                        at.aimon.sandbox.workspace.InMemorySandboxWorkspaceStore::new)
                .withBean("storeB", at.aimon.sandbox.workspace.SandboxWorkspaceStore.class,
                        at.aimon.sandbox.workspace.InMemorySandboxWorkspaceStore::new)
                .run(context -> assertThat(context).getFailure().hasStackTraceContaining("storeA"));
    }
}
