package com.minebridge.linkedplayer.runtime;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.discord.DiscordGuildBanEvent;
import com.minebridge.api.discord.DiscordGuildEventRegistrar;
import com.minebridge.api.discord.DiscordGuildUnbanEvent;
import com.minebridge.api.discord.DiscordRoleService;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.auth.AuthMeAuthProvider;
import com.minebridge.linkedplayer.auth.AuthProviderRegistry;
import com.minebridge.linkedplayer.auth.AutoAuthProvider;
import com.minebridge.linkedplayer.auth.FloodgateAuthProvider;
import com.minebridge.linkedplayer.auth.LibreLoginAuthProvider;
import com.minebridge.linkedplayer.auth.LoginSecurityAuthProvider;
import com.minebridge.linkedplayer.auth.NLoginAuthProvider;
import com.minebridge.linkedplayer.auth.OpenLoginAuthProvider;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.auth.PremiumAuthProvider;
import com.minebridge.linkedplayer.auth.SparkLoginUnsupportedAuthProvider;
import com.minebridge.linkedplayer.auth.TrustedProxyAuthProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.discord.BanSyncService;
import com.minebridge.linkedplayer.discord.CoreDiscordRoleGateway;
import com.minebridge.linkedplayer.discord.DiscordLinkCommandRegistrar;
import com.minebridge.linkedplayer.discord.DiscordRoleGateway;
import com.minebridge.linkedplayer.discord.GuildBanEvent;
import com.minebridge.linkedplayer.discord.GuildUnbanEvent;
import com.minebridge.linkedplayer.discord.RoleSyncService;
import com.minebridge.linkedplayer.discord.UnavailableDiscordRoleGateway;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.minecraft.AuthMeSessionListener;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
    private volatile DiscordGuildEventRegistrar activeGuildEventRegistrar;
    private final AtomicBoolean componentsRegistered = new AtomicBoolean();
    private final AtomicBoolean guildEventsRegistered = new AtomicBoolean();
    private final AtomicReference<DiscordRoleGateway> activeRoleGateway =
        new AtomicReference<>(new UnavailableDiscordRoleGateway());
    private volatile Consumer<DiscordGuildBanEvent> registeredBanListener;
    private volatile Consumer<DiscordGuildUnbanEvent> registeredUnbanListener;
    private volatile AuditLogRepository auditLogRepository;
    private volatile AuditLogger auditLogger;
    private volatile RoleSyncService roleSyncService;
    private volatile BanSyncService banSyncService;
    private volatile ScheduledExecutorService roleScheduler;
    private volatile AuthMeSessionListener sessionListener;
    private volatile java.util.function.Supplier<com.minebridge.linkedplayer.LinkedPlayerPlugin.ReloadResult> reloadHandler;
    private final AtomicBoolean reloadingViaExtension = new AtomicBoolean();

    public void setReloadHandler(
            java.util.function.Supplier<com.minebridge.linkedplayer.LinkedPlayerPlugin.ReloadResult> reloadHandler) {
        this.reloadHandler = reloadHandler;
    }

    public boolean isReloadingViaExtension() {
        return reloadingViaExtension.get();
    }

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
            authProvider = createAuthProvider(config);
            PlayerAuthProvider.AvailabilityReport availability = authProvider.checkAvailability(plugin.getServer());
            if (!availability.isAvailable()) {
                logProviderUnavailableDiagnostics(config, authProvider, availability);
            }
            authProvider.validateStartup(plugin.getServer());
            plugin.getLogger().info("Selected identity provider: " + authProvider.getProviderName());
            if (authProvider instanceof AutoAuthProvider auto) {
                for (String diag : auto.diagnostics()) {
                    plugin.getLogger().info("Auth detection: " + diag);
                }
                if (!auto.isAvailable()) {
                    plugin.getLogger().severe(
                        "Account linking is DISABLED: server is running in offline-mode with no "
                            + "unambiguous trusted authentication provider. Install a supported "
                            + "auth plugin or configure Velocity modern forwarding.");
                }
            }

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
                new DiscordRoleGateway() {
                    @Override
                    public CompletableFuture<Result> grantRole(
                        long guildId, long roleId, String discordUserId) {
                        return activeRoleGateway.get().grantRole(guildId, roleId, discordUserId);
                    }

                    @Override
                    public CompletableFuture<Result> removeRole(
                        long guildId, long roleId, String discordUserId) {
                        return activeRoleGateway.get().removeRole(guildId, roleId, discordUserId);
                    }
                },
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
            if (plugin.getServer() != null && plugin.getServer().getScheduler() != null) {
                linkingService.setAuthVerifier(this::verifyMinecraftPlayerAsync);
            }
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
                guildEventsRegistered::get,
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
        AuthMeSessionListener listener = new AuthMeSessionListener(plugin, linkingService, auditLogger);
        listener.register();
        this.sessionListener = listener;
        PlayerAuthProvider activeAuth = this.authProvider;
        if (activeAuth != null) {
            activeAuth.registerListeners(plugin, uuid -> {
                if (uuid == null || !isActive()) {
                    return;
                }
                linkingService.cancelActiveByMinecraft(uuid).whenComplete((cancelled, failure) -> {
                    if (failure != null) {
                        plugin.getLogger().log(Level.WARNING,
                            "Could not cancel pending linking attempt on session invalidation for UUID " + uuid,
                            failure);
                        return;
                    }
                    if (cancelled != null && cancelled > 0 && auditLogger != null) {
                        try {
                            auditLogger.record(new com.minebridge.linkedplayer.domain.AuditEvent(
                                com.minebridge.linkedplayer.domain.AuditEvents.LINK_CANCELLED,
                                com.minebridge.linkedplayer.domain.AuditEvent.SUCCESS,
                                null,
                                uuid.toString(),
                                "SYSTEM",
                                activeAuth.getId(),
                                "session-invalidated;cancelled=" + cancelled,
                                java.time.Instant.now()));
                        } catch (RuntimeException auditFailure) {
                            plugin.getLogger().log(Level.WARNING,
                                "Failed to record session-invalidation audit event", auditFailure);
                        }
                    }
                });
            });
        }
    }

    private CompletableFuture<PlayerAuthProvider.AuthResult> verifyMinecraftPlayerAsync(java.util.UUID minecraftUuid) {
        if (!isActive()) {
            return CompletableFuture.completedFuture(
                PlayerAuthProvider.AuthResult.unavailable("LinkedPlayer runtime is not active."));
        }
        PlayerAuthProvider activeAuth = this.authProvider;
        if (activeAuth == null) {
            return CompletableFuture.completedFuture(
                PlayerAuthProvider.AuthResult.unavailable("No authentication provider is initialized."));
        }
        org.bukkit.Server server = plugin.getServer();
        if (server == null) {
            return CompletableFuture.completedFuture(
                PlayerAuthProvider.AuthResult.unavailable("Server is unavailable."));
        }
        if (server.isPrimaryThread()) {
            return CompletableFuture.completedFuture(verifyOnlinePlayer(server, activeAuth, minecraftUuid));
        }
        CompletableFuture<PlayerAuthProvider.AuthResult> future = new CompletableFuture<>();
        try {
            server.getScheduler().runTask(plugin, () -> {
                try {
                    future.complete(verifyOnlinePlayer(server, activeAuth, minecraftUuid));
                } catch (Throwable t) {
                    future.complete(PlayerAuthProvider.AuthResult.unknown(
                        "Failed to verify Minecraft player authentication state."));
                }
            });
        } catch (RuntimeException schedulingError) {
            future.complete(PlayerAuthProvider.AuthResult.unavailable(
                "Unable to schedule Minecraft authentication verification."));
        }
        return future;
    }

    private static PlayerAuthProvider.AuthResult verifyOnlinePlayer(
            org.bukkit.Server server,
            PlayerAuthProvider activeAuth,
            java.util.UUID minecraftUuid) {
        org.bukkit.entity.Player player = server.getPlayer(minecraftUuid);
        if (player == null || !player.isOnline()) {
            return PlayerAuthProvider.AuthResult.rejected(
                "Minecraft player must be online and authenticated.");
        }
        PlayerAuthProvider.AuthResult result = activeAuth.verify(player);
        return result != null
            ? result
            : PlayerAuthProvider.AuthResult.unknown("Authentication provider returned null.");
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
        activeRoleGateway.set(new UnavailableDiscordRoleGateway());
        DiscordGuildEventRegistrar guildRegistrar = activeGuildEventRegistrar;
        if (guildRegistrar != null && guildEventsRegistered.compareAndSet(true, false)) {
            try {
                if (registeredBanListener != null) {
                    guildRegistrar.unregisterBanListener(registeredBanListener);
                }
                if (registeredUnbanListener != null) {
                    guildRegistrar.unregisterUnbanListener(registeredUnbanListener);
                }
            } catch (Throwable cleanupFailure) {
                plugin.getLogger().log(Level.WARNING,
                    "Failed to unregister Discord guild event listeners", cleanupFailure);
            }
        }
        activeGuildEventRegistrar = null;
        registeredBanListener = null;
        registeredUnbanListener = null;
        RoleSyncService roleService = roleSyncService;
        if (roleService != null) {
            roleService.shutdown();
        }
        ScheduledExecutorService scheduler = roleScheduler;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        AuthMeSessionListener listener = sessionListener;
        if (listener != null) {
            listener.unregister();
            sessionListener = null;
        }
        PlayerAuthProvider activeAuth = authProvider;
        if (activeAuth != null) {
            try {
                activeAuth.unregisterListeners();
            } catch (Throwable cleanupFailure) {
                plugin.getLogger().log(Level.WARNING,
                    "Failed to unregister auth provider listeners", cleanupFailure);
            }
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
        bindCoreDiscordServices(context);
    }

    private void bindCoreDiscordServices(MineBridgeExtensionContext context) {
        try {
            DiscordRoleService coreRoles = context.getRoleService();
            activeRoleGateway.set(coreRoles != null
                ? new CoreDiscordRoleGateway(coreRoles)
                : new UnavailableDiscordRoleGateway());
        } catch (UnsupportedOperationException | IllegalStateException unavailable) {
            activeRoleGateway.set(new UnavailableDiscordRoleGateway());
            if (config.roleSyncEnabled()) {
                plugin.getLogger().warning(
                    "Discord role management unavailable from MineBridge Core: "
                        + unavailable.getMessage());
            }
        }

        if (config.banSyncEnabled() && !guildEventsRegistered.get()) {
            try {
                DiscordGuildEventRegistrar guildEvents = context.getGuildEvents();
                if (guildEvents == null) {
                    plugin.getLogger().warning(
                        "ban-sync.enabled is true, but MineBridge Core returned no guild event registrar.");
                    return;
                }
                Consumer<DiscordGuildBanEvent> banListener = event ->
                    banSyncService.handleGuildBan(new GuildBanEvent(
                        event.guildId(), Long.toString(event.userId()), null))
                        .whenComplete((res, err) -> {
                            if (err != null) {
                                plugin.getLogger().log(Level.WARNING,
                                    "Ban sync handling failed", err);
                            }
                        });
                Consumer<DiscordGuildUnbanEvent> unbanListener = event ->
                    banSyncService.handleGuildUnban(new GuildUnbanEvent(
                        event.guildId(), Long.toString(event.userId())))
                        .whenComplete((res, err) -> {
                            if (err != null) {
                                plugin.getLogger().log(Level.WARNING,
                                    "Unban sync handling failed", err);
                            }
                        });
                guildEvents.registerBanListener(banListener);
                guildEvents.registerUnbanListener(unbanListener);
                registeredBanListener = banListener;
                registeredUnbanListener = unbanListener;
                activeGuildEventRegistrar = guildEvents;
                guildEventsRegistered.set(true);
            } catch (UnsupportedOperationException | IllegalStateException unavailable) {
                plugin.getLogger().warning(
                    "Discord guild ban events unavailable from MineBridge Core: "
                        + unavailable.getMessage());
            }
        }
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
        java.util.function.Supplier<com.minebridge.linkedplayer.LinkedPlayerPlugin.ReloadResult> handler =
            this.reloadHandler;
        if (handler != null && reloadingViaExtension.compareAndSet(false, true)) {
            try {
                com.minebridge.linkedplayer.LinkedPlayerPlugin.ReloadResult outcome = handler.get();
                if (outcome != null && !outcome.successful()) {
                    throw new IllegalStateException(outcome.message());
                }
                return;
            } finally {
                reloadingViaExtension.set(false);
            }
        }
        SlashCommandRegistrar registrar = context.getSlashCommands();
        activeSlashRegistrar = registrar;
        if (slashCommandsRegistered.compareAndSet(false, true)) {
            discordCommandRegistrar.register(registrar);
        }
        registerComponents(context);
        bindCoreDiscordServices(context);
    }

    private void logProviderUnavailableDiagnostics(
            LinkedPlayerConfig cfg,
            PlayerAuthProvider provider,
            PlayerAuthProvider.AvailabilityReport report) {
        plugin.getLogger().severe("[LinkedPlayer] Authentication provider unavailable.");
        plugin.getLogger().severe("[LinkedPlayer] Configured auth.mode: " + cfg.authMode());
        plugin.getLogger().severe("[LinkedPlayer] Provider: " + provider.getProviderName());
        plugin.getLogger().severe("[LinkedPlayer] Status: " + report.status() + " - " + report.detail());
        plugin.getLogger().severe("[LinkedPlayer] Account linking is disabled until a valid provider is available.");
        plugin.getLogger().severe("[LinkedPlayer] Action: Install/enable the configured provider or set auth.mode to AUTO, then run /linkedplayer reload.");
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

    private static PlayerAuthProvider createAuthProvider(LinkedPlayerConfig config) {
        return switch (config.authMode()) {
            case AUTO -> new AutoAuthProvider(
                config.requireOnlineMode(),
                config.preferredProvider(),
                new AuthProviderRegistry(config),
                config.isProviderEnabled("floodgate"),
                new FloodgateAuthProvider());
            case PREMIUM -> new PremiumAuthProvider();
            case FLOODGATE -> new FloodgateAuthProvider();
            case TRUSTED_PROXY -> new TrustedProxyAuthProvider();
            case AUTHME -> new AuthMeAuthProvider();
            case NLOGIN -> new NLoginAuthProvider();
            case OPENLOGIN -> new OpenLoginAuthProvider();
            case LIBRELOGIN -> new LibreLoginAuthProvider();
            case LOGINSECURITY -> new LoginSecurityAuthProvider();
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
