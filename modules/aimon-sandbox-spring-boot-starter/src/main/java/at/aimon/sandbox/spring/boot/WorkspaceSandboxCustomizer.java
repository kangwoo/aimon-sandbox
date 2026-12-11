package at.aimon.sandbox.spring.boot;

import at.aimon.sandbox.WorkspaceSandbox;

/**
 * Changes the {@link WorkspaceSandbox} assembly after the starter has set what it found — the settings from
 * {@code aimon.sandbox.*}, the provider, and every SPI bean. Every bean of this type is applied, in {@code @Order}.
 */
@FunctionalInterface
public interface WorkspaceSandboxCustomizer {

    /**
     * @param builder
     *            the assembly, with the starter's choices already set
     */
    void customize(WorkspaceSandbox.Builder builder);
}
