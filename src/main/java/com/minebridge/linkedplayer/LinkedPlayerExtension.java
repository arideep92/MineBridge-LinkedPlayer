package com.minebridge.linkedplayer;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;

import java.util.concurrent.atomic.AtomicBoolean;

public final class LinkedPlayerExtension implements MineBridgeExtension {
    private volatile LinkedPlayerRuntime runtime;
    private final AtomicBoolean disabled = new AtomicBoolean();

    void register(MineBridgeBootstrap bootstrap) {
        ExtensionDescriptor descriptor = ExtensionDescriptor.builder()
            .id("linkedplayer")
            .name("MineBridge LinkedPlayer")
            .version("1.0.0-SNAPSHOT")
            .minimumApiVersion(new ApiVersion(1, 0, 0))
            .description("Secure Minecraft-Discord account linking")
            .build();

        bootstrap.register(descriptor, this);
    }

    public void attachRuntime(LinkedPlayerRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public void onExtensionEnable(MineBridgeExtensionContext context) {
        if (runtime != null) {
            runtime.extensionEnabled(context);
        }
    }

    @Override
    public void onExtensionReload(MineBridgeExtensionContext context) {
        if (runtime != null) {
            runtime.extensionReload(context);
        }
    }

    @Override
    public void onExtensionDisable() {
        if (!disabled.compareAndSet(false, true)) {
            return;
        }

        if (runtime != null) {
            runtime.shutdownOnce();
        }
    }
}
