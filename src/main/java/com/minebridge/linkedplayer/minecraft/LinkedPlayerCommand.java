package com.minebridge.linkedplayer.minecraft;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditEvents;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.discord.RoleSyncService;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;

/**
 * Paper/Bukkit {@code /linkedplayer} command handler supporting
 * {@code redeem <code>}, {@code status}, and {@code unlink}.
 */
public final class LinkedPlayerCommand implements CommandExecutor, TabCompleter {
    private static final String GENERIC_REDEEM_FAILURE =
        "That linking code is invalid, expired, or unavailable.";
    private static final String GENERIC_ERROR =
        "Unable to process your linking request right now. Please try again later.";

    private final JavaPlugin plugin;
    private final LinkedPlayerConfig config;
    private final LinkingService linkingService;
    private final PlayerAuthProvider authProvider;
    private final BooleanSupplier activeCheck;
    private final Executor mainThreadExecutor;
    private final RoleSyncService roleSyncService;
    private final AuditLogger auditLogger;

    public LinkedPlayerCommand(
        JavaPlugin plugin,
        LinkedPlayerConfig config,
        LinkingService linkingService,
        PlayerAuthProvider authProvider,
        BooleanSupplier activeCheck) {
        this(
            plugin,
            config,
            linkingService,
            authProvider,
            activeCheck,
            runnable -> plugin.getServer().getScheduler().runTask(plugin, runnable));
    }

    public LinkedPlayerCommand(
        JavaPlugin plugin,
        LinkedPlayerConfig config,
        LinkingService linkingService,
        PlayerAuthProvider authProvider,
        BooleanSupplier activeCheck,
        Executor mainThreadExecutor) {
        this(plugin, config, linkingService, authProvider, activeCheck, mainThreadExecutor,
            null, AuditLogger.NOOP);
    }

    public LinkedPlayerCommand(
        JavaPlugin plugin,
        LinkedPlayerConfig config,
        LinkingService linkingService,
        PlayerAuthProvider authProvider,
        BooleanSupplier activeCheck,
        Executor mainThreadExecutor,
        RoleSyncService roleSyncService,
        AuditLogger auditLogger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.config = Objects.requireNonNull(config, "config");
        this.linkingService = Objects.requireNonNull(linkingService, "linkingService");
        this.authProvider = Objects.requireNonNull(authProvider, "authProvider");
        this.activeCheck = Objects.requireNonNull(activeCheck, "activeCheck");
        this.mainThreadExecutor = Objects.requireNonNull(mainThreadExecutor, "mainThreadExecutor");
        this.roleSyncService = roleSyncService;
        this.auditLogger = auditLogger == null ? AuditLogger.NOOP : auditLogger;
    }

    @Override
    public boolean onCommand(
        CommandSender sender,
        Command command,
        String label,
        String[] args) {
        if (args.length >= 1 && "reload".equalsIgnoreCase(args[0])) {
            return handleReload(sender, args);
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command can only be executed by an online player.");
            return true;
        }
        if (!activeCheck.getAsBoolean()) {
            player.sendMessage("Account linking is currently unavailable.");
            return true;
        }
        if (args.length == 0) {
            sendHelp(player);
            return true;
        }

        String subcommand = args[0].toLowerCase(Locale.ROOT);
        return switch (subcommand) {
            case "link" -> handleLink(player);
            case "redeem" -> handleRedeem(player, args);
            case "status" -> handleStatus(player);
            case "unlink" -> handleUnlink(player);
            case "help" -> {
                sendHelp(player);
                yield true;
            }
            default -> {
                sendUsage(player);
                yield true;
            }
        };
    }

    private boolean handleReload(CommandSender sender, String[] args) {
        if (!sender.hasPermission("linkedplayer.admin")) {
            sender.sendMessage("You do not have permission to reload MineBridge-LinkedPlayer.");
            return true;
        }
        if (args.length != 1) {
            sender.sendMessage("Usage: /linkedplayer reload");
            return true;
        }
        if (plugin instanceof com.minebridge.linkedplayer.LinkedPlayerPlugin lp) {
            com.minebridge.linkedplayer.LinkedPlayerPlugin.ReloadResult result = lp.reloadRuntime();
            sender.sendMessage(result.message());
            return true;
        }
        sender.sendMessage("Reload is unavailable in this runtime.");
        return true;
    }

    private boolean handleLink(Player player) {
        if (!player.hasPermission(config.redeemPermission())) {
            player.sendMessage("You do not have permission to redeem a linking code.");
            return true;
        }
        PlayerAuthProvider.AuthResult auth = verifyPlayer(player, "link");
        if (auth.state() != PlayerAuthProvider.AuthState.AUTHENTICATED || !auth.authenticated()) {
            auditAuthFailure(auth.identityUuid(), "link", auth.failureReason());
            player.sendMessage(auth.failureReason());
            return true;
        }
        UUID playerUuid = auth.identityUuid();
        String playerName = player.getName();
        // The six-digit code is delivered only via this player's private
        // chat (deliverAsyncResult messages the player directly) and is
        // never logged or broadcast.
        CompletableFuture<LinkingService.StartLinkResult> future =
            linkingService.startLinkingFromMinecraft(playerUuid, playerName);
        deliverAsyncResult(playerUuid, future, result -> switch (result.status()) {
                case CREATED -> "[MineBridge] Your linking code is: " + result.rawCode() + "\n"
                    + "Send this code to the MineBridge bot in Discord DM (use /link code <code>).\n"
                    + "This code expires in " + codeExpiryMinutes() + " minutes. "
                    + "Never share it with anyone else.";
                case CONFLICT ->
                    "Your Minecraft account is already linked, or you already have a linking code. "
                        + "Run /linkedplayer status, or /linkedplayer unlink first.";
                case RATE_LIMITED ->
                    "You are requesting linking codes too quickly. Please wait a moment and try again.";
                case INVALID_IDENTITY ->
                    "Your Minecraft identity could not be verified.";
            },
            result -> {
                if (result.status() == LinkingService.StartLinkStatus.CREATED) {
                    linkingService.cancelActiveByMinecraft(playerUuid).whenComplete((ignored, failure) -> {
                        if (failure != null) {
                            plugin.getLogger().log(Level.WARNING,
                                "Could not cancel an undelivered linking code for UUID " + playerUuid,
                                failure);
                        }
                    });
                }
            });
        return true;
    }

    private String codeExpiryMinutes() {
        long seconds = config.codeLifetimeSeconds();
        return Long.toString(Math.max(1, (seconds + 59) / 60));
    }

    private void auditAuthFailure(UUID uuid, String command, String reason) {
        try {
            auditLogger.record(new AuditEvent(AuditEvents.AUTH_FAILURE, AuditEvent.REJECTED,
                null, uuid == null ? null : uuid.toString(), "MINECRAFT_SELF",
                uuid == null ? null : uuid.toString(),
                "command=" + command + (reason == null ? "" : ";reason=" + reason),
                java.time.Instant.now()));
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING,
                "Minecraft authentication audit failed [command=" + command + "]", failure);
        }
    }

    private static void sendHelp(Player player) {
        player.sendMessage("[MineBridge] Account linking\n"
            + "/linkedplayer link - get a private 6-digit code to link in Discord\n"
            + "/linkedplayer status - check your link status\n"
            + "/linkedplayer unlink - unlink your accounts\n"
            + "Then open Discord DM with the MineBridge bot and use /link code <code>.");
    }

    private boolean handleRedeem(Player player, String[] args) {
        if (!player.hasPermission(config.redeemPermission())) {
            player.sendMessage("You do not have permission to redeem a linking code.");
            return true;
        }
        if (args.length != 2 || args[1].isBlank()) {
            player.sendMessage("Usage: /linkedplayer redeem <code>");
            return true;
        }

        PlayerAuthProvider.AuthResult auth = verifyPlayer(player, "redeem");
        if (!auth.authenticated()) {
            auditAuthFailure(auth.identityUuid(), "redeem", auth.failureReason());
            player.sendMessage(auth.failureReason());
            return true;
        }

        UUID playerUuid = auth.identityUuid();
        String playerName = player.getName();
        String rawCode = args[1];

        CompletableFuture<LinkingService.RedeemResult> future =
            linkingService.redeemCode(rawCode, playerUuid, playerName);

        deliverAsyncResult(playerUuid, future, result -> switch (result) {
            case CLAIMED ->
                "Code accepted! Return to Discord and run /link confirm to finish linking.";
            case RATE_LIMITED ->
                "You are redeeming codes too quickly. Please wait a moment and try again.";
            case INVALID_IDENTITY ->
                "Your Minecraft identity could not be verified.";
            case INVALID_CODE, INVALID_OR_UNAVAILABLE, EXPIRED, CONFLICT ->
                GENERIC_REDEEM_FAILURE;
        });
        return true;
    }

    private boolean handleStatus(Player player) {
        if (!player.hasPermission(config.statusPermission())) {
            player.sendMessage("You do not have permission to check your link status.");
            return true;
        }

        PlayerAuthProvider.AuthResult auth = verifyPlayer(player, "status");
        if (!auth.authenticated()) {
            auditAuthFailure(auth.identityUuid(), "status", auth.failureReason());
            player.sendMessage(auth.failureReason());
            return true;
        }

        UUID playerUuid = auth.identityUuid();
        deliverAsyncResult(playerUuid, linkingService.statusByMinecraft(playerUuid), status ->
            switch (status.state()) {
                case LINKED ->
                    "Your Minecraft account is currently linked to a Discord account"
                        + (status.linkedAt() != null
                            ? " since " + DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
                                .withZone(ZoneOffset.UTC).format(status.linkedAt()) + "."
                            : ".");
                case PENDING ->
                    "Your Minecraft account has a linking code waiting. In Discord, send it with "
                        + "/link code <code> and press Confirm (codes expire soon).";
                case UNLINKED ->
                    "Your Minecraft account is not currently linked. Run /linkedplayer link to start.";
                case INVALID_IDENTITY ->
                    "Your Minecraft identity could not be verified.";
            });
        return true;
    }

    private boolean handleUnlink(Player player) {
        if (!player.hasPermission(config.unlinkPermission())) {
            player.sendMessage("You do not have permission to unlink your account.");
            return true;
        }

        PlayerAuthProvider.AuthResult auth = verifyPlayer(player, "unlink");
        if (!auth.authenticated()) {
            auditAuthFailure(auth.identityUuid(), "unlink", auth.failureReason());
            player.sendMessage(auth.failureReason());
            return true;
        }

        UUID playerUuid = auth.identityUuid();
        CompletableFuture<String> future = linkingService.statusByMinecraft(playerUuid)
            .thenCompose(prior -> linkingService.unlinkByMinecraft(playerUuid)
                .thenCompose(outcome -> switch (outcome) {
                    case UNLINKED -> {
                        String discordId = prior.discordUserId();
                        if (roleSyncService != null && discordId != null) {
                            yield roleSyncService.removeOnUnlink(discordId, playerUuid.toString())
                                .thenApply(role -> "Your Minecraft account has been unlinked from Discord."
                                    + roleSuffix(role));
                        }
                        yield CompletableFuture.completedFuture(
                            "Your Minecraft account has been unlinked from Discord.");
                    }
                    case CANCELLED_ACTIVE_ONLY -> CompletableFuture.completedFuture(
                        "Your active linking request has been cancelled.");
                    case NOT_LINKED -> CompletableFuture.completedFuture(
                        "Your Minecraft account is not currently linked.");
                    case INVALID_IDENTITY -> CompletableFuture.completedFuture(
                        "Your Minecraft identity could not be verified.");
                }));
        deliverAsyncResult(playerUuid, future, message -> message);
        return true;
    }

    private static String roleSuffix(RoleSyncService.RoleSyncResult role) {
        if (role == null) {
            return "";
        }
        return switch (role.status()) {
            case REMOVED -> " Linked Discord role removed.";
            case GRANTED, SKIPPED_DISABLED -> "";
            case UNAVAILABLE -> " Discord role removal is currently unavailable "
                + "(Core disconnected or capability missing); an administrator can review /link logs.";
            case FAILED -> " Discord role removal failed; an administrator can review /link logs.";
        };
    }

    private PlayerAuthProvider.AuthResult verifyPlayer(Player player, String commandName) {
        try {
            PlayerAuthProvider.AuthResult result =
                Objects.requireNonNull(authProvider.verify(player), "Auth provider returned null");
            boolean strictlyAuthed = result.state() == PlayerAuthProvider.AuthState.AUTHENTICATED
                && result.authenticated();
            if (!strictlyAuthed) {
                if (result.failureReason() == null || result.failureReason().isBlank()) {
                    return PlayerAuthProvider.AuthResult.rejected(
                        "Your Minecraft identity could not be verified.");
                }
                return result.authenticated()
                    ? PlayerAuthProvider.AuthResult.unknown(result.failureReason())
                    : result;
            }
            if (PlayerAuthProvider.isZeroUuid(result.identityUuid())) {
                throw new IllegalStateException(
                    "Authentication provider accepted a player without a valid identity UUID");
            }
            return result;
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE,
                "Minecraft authentication provider failed [command=" + commandName + "]", failure);
            return PlayerAuthProvider.AuthResult.unknown(GENERIC_ERROR);
        }
    }

    private <T> void deliverAsyncResult(
        UUID playerUuid,
        CompletableFuture<T> future,
        java.util.function.Function<T, String> formatter) {
        deliverAsyncResult(playerUuid, future, formatter, ignored -> {
        });
    }

    private <T> void deliverAsyncResult(
        UUID playerUuid,
        CompletableFuture<T> future,
        java.util.function.Function<T, String> formatter,
        Consumer<T> undeliveredResult) {
        future.whenComplete((result, failure) -> {
            if (failure != null) {
                plugin.getLogger().log(Level.WARNING,
                    "Minecraft /linkedplayer operation failed for UUID " + playerUuid, failure);
            }
            if (!activeCheck.getAsBoolean()) {
                return;
            }
            try {
                mainThreadExecutor.execute(() -> {
                    if (!activeCheck.getAsBoolean()) {
                        return;
                    }
                    Player online = plugin.getServer().getPlayer(playerUuid);
                    if (online == null || !online.isOnline() || !authProvider.isAuthenticated(online)) {
                        if (failure == null && result != null) {
                            undeliveredResult.accept(result);
                        }
                        return;
                    }
                    String message;
                    try {
                        message = failure != null ? GENERIC_ERROR : formatter.apply(result);
                    } catch (RuntimeException formattingFailure) {
                        plugin.getLogger().log(Level.SEVERE,
                            "Could not format /linkedplayer response for UUID " + playerUuid,
                            formattingFailure);
                        message = GENERIC_ERROR;
                    }
                    try {
                        online.sendMessage(message);
                    } catch (RuntimeException deliveryFailure) {
                        plugin.getLogger().log(Level.WARNING,
                            "Could not deliver /linkedplayer response for UUID " + playerUuid,
                            deliveryFailure);
                    }
                });
            } catch (RuntimeException schedulingFailure) {
                plugin.getLogger().log(Level.WARNING,
                    "Could not schedule /linkedplayer response for UUID " + playerUuid,
                    schedulingFailure);
            }
        });
    }

    private static void sendUsage(Player player) {
        player.sendMessage("Usage: /linkedplayer <link|status|unlink|help|reload>");
    }

    @Override
    public List<String> onTabComplete(
        CommandSender sender,
        Command command,
        String alias,
        String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        if (!(sender instanceof Player player)) {
            return sender.hasPermission("linkedplayer.admin") && "reload".startsWith(prefix)
                ? List.of("reload") : List.of();
        }
        return List.of("link", "help", "status", "unlink", "redeem", "reload").stream()
            .filter(sub -> sub.startsWith(prefix))
            .filter(sub -> switch (sub) {
                case "link", "redeem" -> player.hasPermission(config.redeemPermission());
                case "help" -> true;
                case "status" -> player.hasPermission(config.statusPermission());
                case "unlink" -> player.hasPermission(config.unlinkPermission());
                case "reload" -> player.hasPermission("linkedplayer.admin");
                default -> false;
            })
            .toList();
    }
}
