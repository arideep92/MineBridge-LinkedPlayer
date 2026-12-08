package com.minebridge.linkedplayer;

import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeBootstrapProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.plugin.java.JavaPlugin;

public final class LinkedPlayerPlugin extends JavaPlugin {
    private volatile LinkedPlayerRuntime runtime;
    private volatile LinkedPlayerExtension extension;

    @Override
    public void onLoad() {
        MineBridgeBootstrapProvider.get().ifPresent(bootstrap ->
            registerExtension(bootstrap));
    }

    private void registerExtension(MineBridgeBootstrap bootstrap) {
        extension = new LinkedPlayerExtension();
        extension.register(bootstrap);
    }

    @Override
    public void onEnable() {
        try {
            LinkedPlayerConfig config = LinkedPlayerConfig.load(this);
            runtime = new LinkedPlayerRuntime(this, config);
            runtime.start();
            if (extension != null) {
                extension.attachRuntime(runtime);
            }

            if (extension == null) {
                getLogger().warning(
                    "MineBridge bootstrap was unavailable during onLoad; "
                        + "extension lifecycle integration remains disabled");
            }
        } catch (Exception e) {
            getLogger().severe("LinkedPlayer failed to start: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        // Bukkit disable intentionally does not close the database. Core-owned
        // extension disable is responsible for the final runtime shutdown.
        if (runtime != null) {
            runtime.stopBukkitAdmission();
        }

        // If Core never made the extension available, there is no Core interaction
        // drain to coordinate. This fallback is isolated to that unavailable-Core case.
        if (extension == null && runtime != null) {
            runtime.shutdownOnce();
        }
    }
}
