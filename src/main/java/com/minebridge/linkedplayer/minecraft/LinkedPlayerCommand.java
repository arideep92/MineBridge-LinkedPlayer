package com.minebridge.linkedplayer.minecraft;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.domain.LinkingService;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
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
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.config = Objects.requireNonNull(config, "config");
        this.linkingService = Objects.requireNonNull(linkingService, "linkingService");
        this.authProvider = Objects.requireNonNull(authProvider, "authProvider");
        this.activeCheck = Objects.requireNonNull(activeCheck, "activeCheck");
        this.mainThreadExecutor = Objects.requireNonNull(mainThreadExecutor, "mainThreadExecutor");
    }

    @Override
    public boolean onCommand(
        CommandSender sender,
        Command command,
        String label,
        String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command can only be executed by an online player.");
            return true;
        }
        if (!activeCheck.getAsBoolean()) {
            player.sendMessage("Account linking is currently unavailable.");
            return true;
        }
        if (args.length == 0) {
            sendUsage(player);
            return true;
        }

        String subcommand = args[0].toLowerCase(Locale.ROOT);
        return switch (subcommand) {
            case "redeem" -> handleRedeem(player, args);
            case "status" -> handleStatus(player);
            case "unlink" -> handleUnlink(player);
            default -> {
                sendUsage(player);
                yield true;
            }
        };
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

        PlayerAuthProvider.AuthResult auth = authProvider.verify(player);
        if (!auth.authenticated()) {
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

        PlayerAuthProvider.AuthResult auth = authProvider.verify(player);
        if (!auth.authenticated()) {
            player.sendMessage(auth.failureReason());
            return true;
        }

        UUID playerUuid = auth.identityUuid();
        deliverAsyncResult(playerUuid, linkingService.statusByMinecraft(playerUuid), status ->
            switch (status.state()) {
                case LINKED ->
                    "Your Minecraft account is currently linked to a Discord account.";
                case PENDING, UNLINKED ->
                    "Your Minecraft account is not currently linked to a Discord account.";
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

        PlayerAuthProvider.AuthResult auth = authProvider.verify(player);
        if (!auth.authenticated()) {
            player.sendMessage(auth.failureReason());
            return true;
        }

        UUID playerUuid = auth.identityUuid();
        deliverAsyncResult(playerUuid, linkingService.unlinkByMinecraft(playerUuid), outcome ->
            switch (outcome) {
                case UNLINKED ->
                    "Your Minecraft account has been unlinked from Discord.";
                case CANCELLED_ACTIVE_ONLY ->
                    "Your active linking request has been cancelled.";
                case NOT_LINKED ->
                    "Your Minecraft account is not currently linked.";
                case INVALID_IDENTITY ->
                    "Your Minecraft identity could not be verified.";
            });
        return true;
    }

    private <T> void deliverAsyncResult(
        UUID playerUuid,
        CompletableFuture<T> future,
        java.util.function.Function<T, String> formatter) {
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
                    if (online == null || !online.isOnline()) {
                        return;
                    }
                    String message = failure != null ? GENERIC_ERROR : formatter.apply(result);
                    online.sendMessage(message);
                });
            } catch (RuntimeException schedulingFailure) {
                // Plugin disabling during shutdown: delivery is best-effort only.
                plugin.getLogger().log(Level.FINE,
                    "Could not schedule /linkedplayer reply during shutdown", schedulingFailure);
            }
        });
    }

    private static void sendUsage(Player player) {
        player.sendMessage("Usage: /linkedplayer <redeem <code>|status|unlink>");
    }

    @Override
    public List<String> onTabComplete(
        CommandSender sender,
        Command command,
        String alias,
        String[] args) {
        if (!(sender instanceof Player player) || args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        return List.of("redeem", "status", "unlink").stream()
            .filter(sub -> sub.startsWith(prefix))
            .filter(sub -> switch (sub) {
                case "redeem" -> player.hasPermission(config.redeemPermission());
                case "status" -> player.hasPermission(config.statusPermission());
                case "unlink" -> player.hasPermission(config.unlinkPermission());
                default -> false;
            })
            .toList();
    }
}
