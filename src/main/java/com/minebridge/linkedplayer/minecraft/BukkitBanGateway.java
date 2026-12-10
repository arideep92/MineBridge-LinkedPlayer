package com.minebridge.linkedplayer.minecraft;

import com.minebridge.linkedplayer.discord.MinecraftBanGateway;
import io.papermc.paper.ban.BanListType;
import org.bukkit.Server;
import org.bukkit.ban.ProfileBanList;
import org.bukkit.entity.Player;
import com.destroystokyo.paper.profile.PlayerProfile;
import java.time.Instant;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Real Minecraft ban gateway using Paper's profile ban list. Every
 * operation is scheduled on the Bukkit main thread (the supplied executor)
 * because the ban list is not thread-safe for concurrent use. Bans are
 * addressed strictly by authenticated UUID-derived profile.
 */
public final class BukkitBanGateway implements MinecraftBanGateway {
    private static final Logger LOGGER = Logger.getLogger(BukkitBanGateway.class.getName());

    private final Server server;
    private final Executor mainThread;

    public BukkitBanGateway(Server server, Executor mainThread) {
        // Server may be null only in headless tests; operations then fail explicitly.
        this.server = server;
        this.mainThread = Objects.requireNonNull(mainThread, "mainThread");
    }

    @Override
    public CompletableFuture<Result> banByUuid(
        UUID minecraftUuid, String playerName, String reason, String source) {
        Objects.requireNonNull(minecraftUuid, "minecraftUuid");
        if (server == null) {
            return CompletableFuture.completedFuture(Result.unavailable("Bukkit server unavailable"));
        }
        return onMain(() -> {
            ProfileBanList bans = server.getBanList(BanListType.PROFILE);
            PlayerProfile profile = profile(minecraftUuid, playerName);
            bans.addBan(profile, reason, (Instant) null, source);
            Player online = server.getPlayer(minecraftUuid);
            if (online != null && online.isOnline()) {
                try {
                    online.kick(net.kyori.adventure.text.Component.text(shortKickMessage(reason)));
                } catch (RuntimeException kickFailure) {
                    LOGGER.log(Level.WARNING,
                        "Player was banned but the disconnect failed [minecraftUuid="
                            + minecraftUuid + "]", kickFailure);
                }
            }
            return Result.success();
        }).handle((result, failure) -> failure != null
            ? logFailure("ban", minecraftUuid, failure) : result);
    }

    @Override
    public CompletableFuture<Result> unbanByUuid(UUID minecraftUuid) {
        Objects.requireNonNull(minecraftUuid, "minecraftUuid");
        if (server == null) {
            return CompletableFuture.completedFuture(Result.unavailable("Bukkit server unavailable"));
        }
        return onMain(() -> {
            ProfileBanList bans = server.getBanList(BanListType.PROFILE);
            PlayerProfile profile = profile(minecraftUuid, null);
            bans.pardon(profile);
            return bans.isBanned(profile)
                ? Result.failed("profile still banned after pardon")
                : Result.success();
        }).handle((result, failure) -> failure != null
            ? logFailure("unban", minecraftUuid, failure) : result);
    }

    @Override
    public CompletableFuture<Boolean> isBannedByUuid(UUID minecraftUuid) {
        Objects.requireNonNull(minecraftUuid, "minecraftUuid");
        if (server == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("Bukkit server unavailable for ban status check"));
        }
        return onMain(() ->
            server.getBanList(BanListType.PROFILE).isBanned(profile(minecraftUuid, null)));
    }

    private static Result logFailure(String operation, UUID minecraftUuid, Throwable failure) {
        LOGGER.log(Level.WARNING,
            "Minecraft ban operation failed [operation=" + operation
                + ", minecraftUuid=" + minecraftUuid + "]", failure);
        return Result.failed(failure.getClass().getSimpleName());
    }

    private PlayerProfile profile(UUID uuid, String playerName) {
        return playerName != null && !playerName.isBlank()
            ? server.createProfileExact(uuid, playerName)
            : server.createProfile(uuid);
    }

    private static String shortKickMessage(String reason) {
        return "You are banned from this Minecraft server.\n" + reason;
    }

    private <T> CompletableFuture<T> onMain(java.util.concurrent.Callable<T> action) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            mainThread.execute(() -> {
                try {
                    future.complete(action.call());
                } catch (Throwable failure) {
                    future.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException schedulingFailure) {
            future.completeExceptionally(schedulingFailure);
        }
        return future;
    }
}
