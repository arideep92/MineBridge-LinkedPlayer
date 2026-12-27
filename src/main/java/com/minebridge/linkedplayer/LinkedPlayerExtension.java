package com.minebridge.linkedplayer;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;

public final class LinkedPlayerExtension implements MineBridgeExtension {
    private LinkedPlayerRuntime runtime;
    private MineBridgeExtensionContext pendingEnableContext;
    private boolean enableRequested;
    private boolean disabled;
    private boolean bukkitDisabled;
    private boolean runtimeAttached;

    void register(MineBridgeBootstrap bootstrap) {
        ExtensionDescriptor descriptor = ExtensionDescriptor.builder()
            .id("linkedplayer")
            .name("MineBridge LinkedPlayer")
            .version("1.1.0")
            .minimumApiVersion(new ApiVersion(1, 3, 0))
            .description("Secure Minecraft-Discord account linking")
            .build();

        bootstrap.register(descriptor, this,
            MineBridgeCapability.SLASH_COMMANDS,
            MineBridgeCapability.INTERACTIVE_COMPONENTS,
            MineBridgeCapability.ROLE_MANAGEMENT,
            MineBridgeCapability.GUILD_MODERATION);
    }

    public synchronized void attachRuntime(LinkedPlayerRuntime runtime) {
        if (runtimeAttached) {
            throw new IllegalStateException("A runtime is already attached");
        }
        java.util.Objects.requireNonNull(runtime, "runtime");
        runtimeAttached = true;
        this.runtime = runtime;
        if (disabled || (bukkitDisabled && !enableRequested)) {
            disabled = true;
            runtime.shutdownOnce();
            return;
        }
        if (enableRequested) {
            runtime.extensionEnabled(pendingEnableContext);
        }
    }

    /**
     * Atomically swaps the attached runtime during a reload without losing the
     * active MineBridge extension context or duplicating registration callbacks.
     */
    synchronized void replaceRuntime(LinkedPlayerRuntime nextRuntime) {
        java.util.Objects.requireNonNull(nextRuntime, "nextRuntime");
        if (disabled) {
            nextRuntime.shutdownOnce();
            return;
        }
        this.runtime = nextRuntime;
        this.runtimeAttached = true;
        if (enableRequested && pendingEnableContext != null) {
            nextRuntime.extensionEnabled(pendingEnableContext);
        }
    }

    synchronized MineBridgeExtensionContext currentContext() {
        return pendingEnableContext;
    }

    @Override
    public synchronized void onExtensionEnable(MineBridgeExtensionContext context) {
        if (disabled) {
            return;
        }
        enableRequested = true;
        pendingEnableContext = java.util.Objects.requireNonNull(context, "context");
        if (runtime != null && runtimeAttached) {
            runtime.extensionEnabled(context);
        }
    }

    @Override
    public synchronized void onExtensionReload(MineBridgeExtensionContext context) {
        if (runtime != null && runtimeAttached && !disabled) {
            runtime.extensionReload(context);
        }
    }

    @Override
    public synchronized void onExtensionDisable() {
        if (disabled) {
            return;
        }
        disabled = true;
        pendingEnableContext = null;
        if (runtime != null && runtimeAttached) {
            runtime.shutdownOnce();
        }
    }

    synchronized void onBukkitDisable() {
        bukkitDisabled = true;
        if (!enableRequested && !disabled) {
            disabled = true;
            if (runtime != null && runtimeAttached) {
                runtime.shutdownOnce();
            }
        }
    }

    synchronized void onRuntimeStartFailed() {
        disabled = true;
        enableRequested = false;
        pendingEnableContext = null;
        if (runtime != null) {
            runtime.shutdownOnce();
        }
    }

    synchronized boolean isEnabled() {
        return enableRequested && runtimeAttached && !disabled;
    }

    synchronized boolean isDisabled() {
        return disabled;
    }
}
