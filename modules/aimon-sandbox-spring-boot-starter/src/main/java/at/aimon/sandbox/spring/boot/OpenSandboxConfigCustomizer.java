package at.aimon.sandbox.spring.boot;

import at.aimon.sandbox.opensandbox.OpenSandboxProviderConfig;

/**
 * Adds to the OpenSandbox provider's configuration what properties cannot carry — credential definitions with their
 * secret suppliers, a volume reclaimer, an API key read from a vault — after {@code aimon.sandbox.opensandbox.*} has
 * been applied. Every bean of this type is applied, in {@code @Order}.
 */
@FunctionalInterface
public interface OpenSandboxConfigCustomizer {

    /**
     * @param builder
     *            the configuration, with the properties already applied
     */
    void customize(OpenSandboxProviderConfig.Builder builder);
}
