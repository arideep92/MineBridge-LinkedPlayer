package com.minebridge.linkedplayer.runtime;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.auth.PremiumAuthProvider;
import com.minebridge.linkedplayer.auth.SparkLoginUnsupportedAuthProvider;
import com.minebridge.linkedplayer.auth.TrustedProxyAuthProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.discord.DiscordLinkCommandRegistrar;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.minecraft.LinkedPlayerCommand;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LinkedPlayerRuntime {
    private final JavaPlugin plugin;
    private final LinkedPlayerConfig config;
    private final AtomicBoolean bukkitAdmissionStopped = new AtomicBoolean();
    private final AtomicBoolean shutdown = new AtomicBoolean();
    private final AtomicBoolean slashCommandsRegistered = new AtomicBoolean();
    private volatile boolean started;
    private volatile HmacDigestService digestService;
    private volatile LinkingCodeGenerator codeGenerator;
    private volatile DatabaseManager database;
    private volatile LinkAttemptRepository repository;
    private volatile PlayerAuthProvider authProvider;
    private volatile LinkingService linkingService;
    private volatile DiscordLinkCommandRegistrar discordCommandRegistrar;
    private volatile SlashCommandRegistrar activeSlashRegistrar;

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
            authProvider = createAuthProvider(config.authMode());
            authProvider.validateStartup(plugin.getServer());

            codeGenerator = new LinkingCodeGenerator();

            Path secretPath = plugin.getDataFolder().toPath().resolve(config.hmacSecretFile());
            HmacSecretFile secretFile = HmacSecretFile.loadOrCreate(secretPath);
            digestService = new HmacDigestService(secretFile.secret());

            Path databasePath = plugin.getDataFolder().toPath().resolve(config.databaseFile());
            database = new DatabaseManager(databasePath);
            repository = new LinkAttemptRepository(database);
            database.initialize();

            Clock clock = Clock.systemUTC();
            linkingService = new LinkingService(
                repository,
                digestService,
                codeGenerator,
                clock,
                new SlidingWindowRateLimiter(
                    config.discordStartPerMinute(), Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(
                    config.minecraftRedeemPerMinute(), Duration.ofMinutes(1), clock),
                Duration.ofSeconds(config.codeLifetimeSeconds()),
                Duration.ofSeconds(config.confirmationLifetimeSeconds()));
            discordCommandRegistrar = new DiscordLinkCommandRegistrar(
                linkingService,
                plugin.getLogger(),
                this::isActive);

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

    public void registerMinecraftCommands() {
        if (!started || shutdown.get()) {
            return;
        }
        PluginCommand command = plugin.getCommand("linkedplayer");
        if (command == null) {
            throw new IllegalStateException("Command 'linkedplayer' is missing from plugin.yml");
        }
        LinkedPlayerCommand executor = new LinkedPlayerCommand(
            plugin, config, linkingService, authProvider, this::isActive);
        command.setExecutor(executor);
        command.setTabCompleter(executor);
    }

    public void stopBukkitAdmission() {
        bukkitAdmissionStopped.set(true);
    }

    public synchronized void shutdownOnce() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        SlashCommandRegistrar registrar = activeSlashRegistrar;
        DiscordLinkCommandRegistrar discordRegistrar = discordCommandRegistrar;
        if (registrar != null && discordRegistrar != null
            && slashCommandsRegistered.compareAndSet(true, false)) {
            try {
                discordRegistrar.unregister(registrar);
            } catch (Throwable cleanupFailure) {
                plugin.getLogger().warning(
                    "Failed to unregister Discord slash commands: " + cleanupFailure.getMessage());
            }
        }
        activeSlashRegistrar = null;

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

    public synchronized void extensionEnabled(MineBridgeExtensionContext context) {
        stopBukkitAdmission();
        if (!started || shutdown.get()) {
            return;
        }
        IntegrationMode mode = context.getApi().getIntegrationMode();
        if (mode == IntegrationMode.WEBHOOK) {
            throw new IllegalStateException(
                "MineBridge-LinkedPlayer slash commands require MineBridge-Core BOT mode "
                    + "(or HYBRID mode), but MineBridge-Core is configured in WEBHOOK mode.");
        }
        SlashCommandRegistrar registrar = context.getSlashCommands();
        activeSlashRegistrar = registrar;
        if (slashCommandsRegistered.compareAndSet(false, true)) {
            discordCommandRegistrar.register(registrar);
        }
    }

    public synchronized void extensionReload(MineBridgeExtensionContext context) {
        if (!started || shutdown.get()) {
            return;
        }
        IntegrationMode mode = context.getApi().getIntegrationMode();
        if (mode == IntegrationMode.WEBHOOK) {
            if (slashCommandsRegistered.compareAndSet(true, false) && activeSlashRegistrar != null) {
                discordCommandRegistrar.unregister(activeSlashRegistrar);
            }
            throw new IllegalStateException(
                "MineBridge-LinkedPlayer slash commands require MineBridge-Core BOT mode "
                    + "(or HYBRID mode), but MineBridge-Core is configured in WEBHOOK mode.");
        }
        SlashCommandRegistrar registrar = context.getSlashCommands();
        activeSlashRegistrar = registrar;
        if (slashCommandsRegistered.compareAndSet(false, true)) {
            discordCommandRegistrar.register(registrar);
        }
    }

    public boolean isActive() {
        return started && !shutdown.get();
    }

    private static PlayerAuthProvider createAuthProvider(LinkedPlayerConfig.AuthMode mode) {
        return switch (mode) {
            case PREMIUM -> new PremiumAuthProvider();
            case TRUSTED_PROXY -> new TrustedProxyAuthProvider();
            case SPARK_LOGIN -> new SparkLoginUnsupportedAuthProvider();
        };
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

    public LinkingService linkingService() {
        return linkingService;
    }

    public PlayerAuthProvider authProvider() {
        return authProvider;
    }
}
