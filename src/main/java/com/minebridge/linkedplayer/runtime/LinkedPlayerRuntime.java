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
    private volatile HmacDigestService digestService;
    private volatile LinkingCodeGenerator codeGenerator;
    private volatile DatabaseManager database;
    private volatile LinkAttemptRepository repository;

    public LinkedPlayerRuntime(JavaPlugin plugin, LinkedPlayerConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public void start() throws Exception {
        codeGenerator = new LinkingCodeGenerator();

        Path secretPath = plugin.getDataFolder().toPath().resolve(config.hmacSecretFile());
        HmacSecretFile secretFile = HmacSecretFile.loadOrCreate(secretPath);
        digestService = new HmacDigestService(secretFile.secret());

        Path databasePath = plugin.getDataFolder().toPath().resolve(config.databaseFile());
        database = new DatabaseManager(databasePath);
        repository = new LinkAttemptRepository(database);
        database.initialize();
    }

    public void stopBukkitAdmission() {
        bukkitAdmissionStopped.set(true);
    }

    public void shutdownOnce() {
        if (database != null) {
            database.shutdown();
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
