package com.minebridge.linkedplayer.runtime;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.auth.PremiumAuthProvider;
import com.minebridge.linkedplayer.auth.SparkLoginUnsupportedAuthProvider;
import com.minebridge.linkedplayer.auth.TrustedProxyAuthProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.discord.BanSyncService;
import com.minebridge.linkedplayer.discord.DiscordLinkCommandRegistrar;
import com.minebridge.linkedplayer.discord.RoleSyncService;
import com.minebridge.linkedplayer.discord.UnavailableDiscordRoleGateway;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.minecraft.LinkedPlayerCommand;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.minecraft.BukkitBanGateway;
import com.minebridge.linkedplayer.storage.AuditLogRepository;
import com.minebridge.linkedplayer.storage.DatabaseAuditLogger;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.SyncedBanRepository;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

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
    private volatile ComponentRegistrar activeComponentRegistrar;
    private final AtomicBoolean componentsRegistered = new AtomicBoolean();
    private volatile AuditLogRepository auditLogRepository;
    private volatile AuditLogger auditLogger;
    private volatile RoleSyncService roleSyncService;
    private volatile BanSyncService banSyncService;
    private volatile ScheduledExecutorService roleScheduler;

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
            database = new DatabaseManager(databasePath, config.busyTimeoutMillis());
            repository = new LinkAttemptRepository(database);
            database.initialize();

            Clock clock = Clock.systemUTC();
            auditLogRepository = new AuditLogRepository(database);
            auditLogger = new DatabaseAuditLogger(auditLogRepository, plugin.getLogger());
            roleScheduler = Executors.newSingleThreadScheduledExecutor(runnable ->
                Thread.ofPlatform().daemon(true).name("minebridge-linkedplayer-roles").unstarted(runnable));
            roleSyncService = new RoleSyncService(
                config.roleSyncEnabled(),
                parseSnowflakeOrZero(config.roleGuildId()),
                parseSnowflakeOrZero(config.linkedRoleId()),
                config.removeRoleOnUnlink(),
                config.roleSyncMaxRetries(),
                1_000L,
                new UnavailableDiscordRoleGateway(),
                auditLogger,
                clock,
                roleScheduler);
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
                Duration.ofSeconds(config.confirmationLifetimeSeconds()),
                new SlidingWindowRateLimiter(
                    config.minecraftRedeemPerMinute(), Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(
                    config.discordCodeEntryPerMinute(), Duration.ofMinutes(1), clock),
                config.maxCodeGenerationAttempts(),
                config.maxFailedEntriesPerCode(),
                auditLogger);
            banSyncService = new BanSyncService(
                config.banSyncEnabled(),
                parseSnowflakeOrZero(config.banSyncGuildId()),
                config.banSyncAutoUnban(),
                linkingService,
                new SyncedBanRepository(database),
                new BukkitBanGateway(plugin.getServer(),
                    runnable -> plugin.getServer().getScheduler().runTask(plugin, runnable)),
                auditLogger,
                clock);
            if (config.roleSyncEnabled()) {
                plugin.getLogger().warning(
                    "roles.enabled is true, but MineBridge Core exposes no Discord "
                        + "role-management API to extensions yet. Role operations will "
                        + "report UNAVAILABLE (never silently succeed) until Core adds one.");
            }
            if (config.banSyncEnabled()) {
                plugin.getLogger().warning(
                    "ban-sync.enabled is true, but MineBridge Core exposes no guild-ban "
                        + "event API to extensions yet. No Discord bans will be received "
                        + "or synchronized until Core adds one.");
            }
            if (config.auditRetentionDays() > 0) {
                java.time.Instant cutoff = clock.instant()
                    .minus(Duration.ofDays(config.auditRetentionDays()));
                auditLogRepository.pruneOlderThan(cutoff).whenComplete((deleted, failure) -> {
                    if (failure != null) {
                        plugin.getLogger().log(Level.WARNING,
                            "Audit log pruning failed", failure);
                    }
                });
            }
            discordCommandRegistrar = new DiscordLinkCommandRegistrar(
                linkingService,
                roleSyncService,
                config.banSyncEnabled(),
                auditLogRepository,
                auditLogger,
                plugin.getLogger(),
                this::isActive);

            started = true;
        } catch (Throwable startupFailure) {
            try {
                shutdownOnce();
                DatabaseManager db = database;
                if (db != null) {
                    db.shutdown();
                }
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
            plugin, config, linkingService, authProvider, this::isActive,
            runnable -> plugin.getServer().getScheduler().runTask(plugin, runnable),
            roleSyncService, auditLogger);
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
                plugin.getLogger().log(Level.WARNING,
                    "Failed to unregister Discord slash commands", cleanupFailure);
            }
        }
        activeSlashRegistrar = null;
        ComponentRegistrar componentRegistrar = activeComponentRegistrar;
        if (componentRegistrar != null && discordCommandRegistrar != null
            && componentsRegistered.compareAndSet(true, false)) {
            try {
                discordCommandRegistrar.unregisterComponents(componentRegistrar);
            } catch (Throwable cleanupFailure) {
                plugin.getLogger().log(Level.WARNING,
                    "Failed to unregister Discord components", cleanupFailure);
            }
        }
        activeComponentRegistrar = null;
        RoleSyncService roleService = roleSyncService;
        if (roleService != null) {
            roleService.shutdown();
        }
        ScheduledExecutorService scheduler = roleScheduler;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }

        DatabaseManager db = database;
        if (db != null) {
            try {
                db.shutdownAsync().get(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                plugin.getLogger().log(Level.WARNING,
                    "Interrupted while waiting for database shutdown", interrupted);
            } catch (java.util.concurrent.TimeoutException timeout) {
                plugin.getLogger().log(Level.WARNING,
                    "Database shutdown did not complete within 5 seconds");
            } catch (java.util.concurrent.ExecutionException cleanupFailure) {
                plugin.getLogger().log(Level.SEVERE,
                    "Database shutdown was incomplete", cleanupFailure.getCause());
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
        registerComponents(context);
    }

    private void registerComponents(MineBridgeExtensionContext context) {
        try {
            ComponentRegistrar registrar = context.getComponents();
            if (registrar == null) {
                plugin.getLogger().warning(
                    "MineBridge context returned no component registrar; "
                        + "Confirm/Cancel buttons are unavailable (use /link confirm).");
                return;
            }
            activeComponentRegistrar = registrar;
            if (componentsRegistered.compareAndSet(false, true)) {
                discordCommandRegistrar.registerComponents(registrar);
            }
        } catch (UnsupportedOperationException | IllegalStateException unavailable) {
            plugin.getLogger().warning(
                "Discord components unavailable: " + unavailable.getMessage()
                    + " Confirm/Cancel buttons disabled; /link confirm still works.");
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
            if (componentsRegistered.compareAndSet(true, false) && activeComponentRegistrar != null) {
                discordCommandRegistrar.unregisterComponents(activeComponentRegistrar);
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
        registerComponents(context);
    }

    private static long parseSnowflakeOrZero(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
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

    public AuditLogRepository auditLogRepository() {
        return auditLogRepository;
    }

    public RoleSyncService roleSyncService() {
        return roleSyncService;
    }

    public BanSyncService banSyncService() {
        return banSyncService;
    }
}
