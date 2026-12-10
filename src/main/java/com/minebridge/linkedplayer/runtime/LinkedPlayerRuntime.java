package com.minebridge.linkedplayer.runtime;

import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LinkedPlayerRuntime {
    private final JavaPlugin plugin;
    private final LinkedPlayerConfig config;
    private final AtomicBoolean bukkitAdmissionStopped = new AtomicBoolean();
    private final AtomicBoolean shutdown = new AtomicBoolean();
    private volatile boolean started;
    private volatile HmacDigestService digestService;
    private volatile LinkingCodeGenerator codeGenerator;
    private volatile DatabaseManager database;
    private volatile LinkAttemptRepository repository;

    public LinkedPlayerRuntime(JavaPlugin plugin, LinkedPlayerConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public synchronized void start() throws Exception {
        if (started) {
            return;
        }
        if (shutdown.get()) {
            throw new IllegalStateException("Runtime has already been shut down");
        }
        try {
            codeGenerator = new LinkingCodeGenerator();

            Path secretPath = plugin.getDataFolder().toPath().resolve(config.hmacSecretFile());
            HmacSecretFile secretFile = HmacSecretFile.loadOrCreate(secretPath);
            digestService = new HmacDigestService(secretFile.secret());

            Path databasePath = plugin.getDataFolder().toPath().resolve(config.databaseFile());
            database = new DatabaseManager(databasePath);
            repository = new LinkAttemptRepository(database);
            database.initialize();
            started = true;
        } catch (Throwable startupFailure) {
            try {
                shutdownOnce();
            } catch (Throwable cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
            if (startupFailure instanceof Exception exception) {
                throw exception;
            }
            if (startupFailure instanceof Error error) {
                throw error;
            }
            throw new Exception(startupFailure);
        }
    }

    public void stopBukkitAdmission() {
        bukkitAdmissionStopped.set(true);
    }

    public synchronized void shutdownOnce() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        DatabaseManager db = database;
        if (db != null) {
            db.shutdown();
            Throwable cleanupFailure = db.cleanupFailure();
            if (cleanupFailure != null) {
                plugin.getLogger().severe(
                    "Database shutdown was incomplete: " + cleanupFailure.getMessage());
            }
        }
    }

    public void extensionEnabled(MineBridgeExtensionContext context) {
        stopBukkitAdmission();
    }

    public void extensionReload(MineBridgeExtensionContext context) {
        // Reload implementation belongs to later lifecycle integration.
    }

    public HmacDigestService digestService() {
        return digestService;
    }

    public LinkingCodeGenerator codeGenerator() {
        return codeGenerator;
    }

    public LinkAttemptRepository repository() {
        return repository;
    }

}
