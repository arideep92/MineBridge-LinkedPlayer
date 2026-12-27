package com.minebridge.linkedplayer;

import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.MineBridgeProvider;
import com.minebridge.api.extension.ExtensionLifecycleService;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeBootstrapProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.runtime.CoreCompatibility;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

public final class LinkedPlayerPlugin extends JavaPlugin {
    public record ReloadResult(boolean successful, String message) {
    }

    private volatile LinkedPlayerRuntime runtime;
    private volatile LinkedPlayerExtension extension;
    private final AtomicBoolean reloadInProgress = new AtomicBoolean();

    @Override
    public void onLoad() {
        // Stage 1 (onLoad): register extension metadata with MineBridge bootstrap only.
        // Do NOT initialize storage or validate optional authentication plugins here,
        // because Bukkit/Paper has not yet executed any plugin's onEnable() method.
        MineBridgeBootstrapProvider.get().ifPresent(bootstrap -> {
            try {
                LinkedPlayerExtension created = new LinkedPlayerExtension();
                created.register(bootstrap);
                extension = created;
            } catch (Throwable registrationFailure) {
                if (extension != null) {
                    extension.onRuntimeStartFailed();
                    extension = null;
                }
                getLogger().log(Level.SEVERE,
                    "LinkedPlayer failed to register with MineBridge bootstrap during onLoad",
                    registrationFailure);
                if (registrationFailure instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(
                    "LinkedPlayer could not register with MineBridge bootstrap during onLoad",
                    registrationFailure);
            }
        });
    }

    @Override
    public void onEnable() {
        // Stage 2 (onEnable): depend (MineBridge) and all declared softdepend auth plugins
        // have now completed onEnable(). Resolve and validate the configured auth provider,
        // initialize storage/linking runtime, register commands/listeners, and attach the
        // runtime to the extension (replaying any pending onExtensionEnable context).
        try {
            Plugin mineBridge = getServer() != null && getServer().getPluginManager() != null
                ? getServer().getPluginManager().getPlugin("MineBridge")
                : null;
            MineBridgeAPI api = MineBridgeProvider.get().orElse(null);
            CoreCompatibility.requireSupportedCore(mineBridge, api);

            if (runtime == null) {
                startRuntime();
            }
            runtime.registerMinecraftCommands();

            if (extension != null) {
                extension.attachRuntime(runtime);
            } else {
                getLogger().warning(
                    "MineBridge bootstrap was unavailable during onLoad; "
                        + "extension lifecycle integration remains disabled.");
            }
        } catch (Throwable startupFailure) {
            getLogger().log(Level.SEVERE,
                "LinkedPlayer could not start: " + startupFailure.getMessage());
            if (runtime != null) {
                runtime.shutdownOnce();
            }
            if (extension != null) {
                extension.onRuntimeStartFailed();
            }
            getServer().getPluginManager().disablePlugin(this);
            if (startupFailure instanceof Error error) {
                throw error;
            }
        }
    }

    /**
     * Candidate-and-swap runtime reload used by all reload routes:
     * {@code /mb reload}, {@code /mb ext reload linkedplayer},
     * {@code /minebridge extensions reload linkedplayer}, and {@code /linkedplayer reload}.
     *
     * <p>When invoked outside {@code onExtensionReload(context)} (for example via
     * {@code /linkedplayer reload}), routes through the public
     * {@link ExtensionLifecycleService} contract on {@link MineBridgeAPI} so every reload
     * route shares Core's concurrency lock, disabled-state check, dispatch gate, and
     * rollback transactions with zero reflective dependence on Core internals.
     */
    public ReloadResult reloadRuntime() {
        LinkedPlayerRuntime current = this.runtime;
        LinkedPlayerExtension ext = this.extension;
        boolean insideCoreReload = current != null && current.isReloadingViaExtension();
        if (!insideCoreReload) {
            if (ext != null && ext.isDisabled()) {
                return new ReloadResult(false,
                    "Cannot reload: MineBridge-LinkedPlayer is currently disabled.");
            }
            return reloadViaPublicLifecycleService();
        }
        return performCandidateSwapReload();
    }

    private ReloadResult reloadViaPublicLifecycleService() {
        MineBridgeAPI api = MineBridgeProvider.get().orElse(null);
        if (api == null) {
            return new ReloadResult(false,
                "Cannot reload: MineBridge API is unavailable.");
        }
        ExtensionLifecycleService lifecycle;
        try {
            lifecycle = api.getExtensionLifecycleService();
        } catch (UnsupportedOperationException unsupported) {
            return new ReloadResult(false,
                "Cannot reload: running MineBridge-Core does not support ExtensionLifecycleService "
                    + "(requires MineBridge-Core >= " + CoreCompatibility.MINIMUM_CORE_VERSION
                    + " / MineBridge-API >= " + CoreCompatibility.MINIMUM_API_VERSION + ").");
        }
        if (lifecycle == null) {
            return new ReloadResult(false,
                "Cannot reload: MineBridge ExtensionLifecycleService is unavailable.");
        }
        ExtensionLifecycleService.LifecycleState state = lifecycle.getLifecycleState("linkedplayer");
        if (state != ExtensionLifecycleService.LifecycleState.ENABLED) {
            return new ReloadResult(false,
                "Cannot reload: MineBridge-LinkedPlayer is not in ENABLED state (current: " + state + ").");
        }
        ExtensionLifecycleService.ReloadResult res = lifecycle.reloadExtension("linkedplayer");
        return new ReloadResult(res.isSuccess(), res.message());
    }

    private synchronized ReloadResult performCandidateSwapReload() {
        if (!reloadInProgress.compareAndSet(false, true)) {
            return new ReloadResult(false, "A LinkedPlayer reload is already in progress.");
        }
        try {
            LinkedPlayerExtension ext = this.extension;
            if (ext != null && ext.isDisabled()) {
                return new ReloadResult(false,
                    "Cannot reload: MineBridge-LinkedPlayer is currently disabled.");
            }

            LinkedPlayerRuntime candidate = null;
            try {
                LinkedPlayerConfig candidateConfig = LinkedPlayerConfig.load(this);
                candidate = new LinkedPlayerRuntime(this, candidateConfig);
                candidate.setReloadHandler(this::performCandidateSwapReload);
                candidate.start();
            } catch (Throwable preparationFailure) {
                if (candidate != null) {
                    try {
                        candidate.shutdownOnce();
                    } catch (Throwable ignored) {
                    }
                }
                String reason = preparationFailure.getMessage() != null
                    ? preparationFailure.getMessage()
                    : preparationFailure.getClass().getSimpleName();
                getLogger().warning("LinkedPlayer reload failed (previous runtime preserved): " + reason);
                return new ReloadResult(false, "Reload failed (previous runtime preserved): " + reason);
            }

            // Re-check disabled state before tearing down the previous runtime.
            if (ext != null && ext.isDisabled()) {
                candidate.shutdownOnce();
                return new ReloadResult(false,
                    "Cannot reload: MineBridge-LinkedPlayer was disabled during reload.");
            }

            LinkedPlayerRuntime previous = this.runtime;
            this.runtime = candidate;

            if (previous != null) {
                try {
                    previous.stopBukkitAdmission();
                    previous.shutdownOnce();
                } catch (Throwable cleanupFailure) {
                    getLogger().log(Level.WARNING,
                        "Error shutting down previous LinkedPlayer runtime during reload", cleanupFailure);
                }
            }

            try {
                candidate.registerMinecraftCommands();
                if (ext != null) {
                    ext.replaceRuntime(candidate);
                }
                String providerName = candidate.authProvider() != null
                    ? candidate.authProvider().getProviderName()
                    : "UNKNOWN";
                return new ReloadResult(true,
                    "MineBridge-LinkedPlayer reloaded (provider: " + providerName + ").");
            } catch (Throwable activationFailure) {
                String reason = activationFailure.getMessage() != null
                    ? activationFailure.getMessage()
                    : activationFailure.getClass().getSimpleName();
                getLogger().log(Level.SEVERE,
                    "LinkedPlayer reloaded runtime failed during activation: " + reason, activationFailure);
                return new ReloadResult(false, "Reload activation failed: " + reason);
            }
        } finally {
            reloadInProgress.set(false);
        }
    }

    private void startRuntime() throws Exception {
        LinkedPlayerConfig config = LinkedPlayerConfig.load(this);
        LinkedPlayerRuntime created = new LinkedPlayerRuntime(this, config);
        created.setReloadHandler(this::performCandidateSwapReload);
        created.start();
        runtime = created;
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
            extension.onBukkitDisable();
        }
    }
}
