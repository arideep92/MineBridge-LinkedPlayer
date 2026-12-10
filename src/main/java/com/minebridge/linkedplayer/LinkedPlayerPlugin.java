package com.minebridge.linkedplayer;

import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeBootstrapProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

public final class LinkedPlayerPlugin extends JavaPlugin {
    private volatile LinkedPlayerRuntime runtime;
    private volatile LinkedPlayerExtension extension;

    @Override
    public void onLoad() {
        MineBridgeBootstrapProvider.get().ifPresent(bootstrap -> {
            try {
                startRuntime();
                extension = new LinkedPlayerExtension();
                extension.attachRuntime(runtime);
                registerExtension(bootstrap);
            } catch (Throwable startupFailure) {
                if (runtime != null) {
                    runtime.shutdownOnce();
                }
                if (extension != null) {
                    extension.onRuntimeStartFailed();
                }
                getLogger().log(Level.SEVERE,
                    "LinkedPlayer failed to initialize before extension registration",
                    startupFailure);
                if (startupFailure instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(
                    "LinkedPlayer could not initialize before extension registration",
                    startupFailure);
            }
        });
    }

    private void registerExtension(MineBridgeBootstrap bootstrap) {
        // Register the exact instance created in onLoad(), which already has the
        // runtime attached. Creating a second instance here would leave the
        // registered extension without a runtime.
        extension.register(bootstrap);
    }

    @Override
    public void onEnable() {
        try {
            if (runtime == null) {
                startRuntime();
            }
            runtime.registerMinecraftCommands();

            if (extension == null) {
                getLogger().warning(
                    "MineBridge bootstrap was unavailable during onLoad; "
                        + "extension lifecycle integration remains disabled");
            }
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "LinkedPlayer failed to start", e);
            if (runtime != null) {
                runtime.shutdownOnce();
            }
            if (extension != null) {
                extension.onRuntimeStartFailed();
            }
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void startRuntime() throws Exception {
        LinkedPlayerConfig config = LinkedPlayerConfig.load(this);
        runtime = new LinkedPlayerRuntime(this, config);
        runtime.start();
    }

    @Override
    public void onDisable() {
        if (runtime != null) {
            runtime.stopBukkitAdmission();
        }

        if (extension == null) {
            if (runtime != null) {
                runtime.shutdownOnce();
            }
        } else {
            // A runtime that never received Core's enable callback has no registered
            // extension interaction work and can be closed on Bukkit disable.
            extension.onBukkitDisable();
        }
    }
}
