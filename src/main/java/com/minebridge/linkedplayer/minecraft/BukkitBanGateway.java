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

/**
 * Real Minecraft ban gateway using Paper's profile ban list. Every
 * operation is scheduled on the Bukkit main thread (the supplied executor)
 * because the ban list is not thread-safe for concurrent use. Bans are
 * addressed strictly by authenticated UUID-derived profile.
 */
public final class BukkitBanGateway implements MinecraftBanGateway {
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
                online.kick(net.kyori.adventure.text.Component.text(shortKickMessage(reason)));
            }
            return Result.success();
        }).handle((result, failure) -> failure != null
            ? Result.failed(failure.getClass().getSimpleName()) : result);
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
            ? Result.failed(failure.getClass().getSimpleName()) : result);
    }

    @Override
    public CompletableFuture<Boolean> isBannedByUuid(UUID minecraftUuid) {
        Objects.requireNonNull(minecraftUuid, "minecraftUuid");
        if (server == null) {
            return CompletableFuture.completedFuture(false);
        }
        return onMain(() ->
            server.getBanList(BanListType.PROFILE).isBanned(profile(minecraftUuid, null)))
            .handle((banned, failure) -> failure == null && Boolean.TRUE.equals(banned));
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
