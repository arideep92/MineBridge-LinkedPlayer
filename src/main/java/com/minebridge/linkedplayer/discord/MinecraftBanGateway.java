package com.minebridge.linkedplayer.discord;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Extension-side boundary for banning/unbanning a Minecraft account by its
 * authenticated UUID (never by username). The production implementation is
 * Bukkit-backed; tests use fakes.
 */
public interface MinecraftBanGateway {

    CompletableFuture<Result> banByUuid(
        UUID minecraftUuid, String playerName, String reason, String source);

    CompletableFuture<Result> unbanByUuid(UUID minecraftUuid);

    CompletableFuture<Boolean> isBannedByUuid(UUID minecraftUuid);

    record Result(Status status, String detail) {
        public enum Status {
            SUCCESS, UNAVAILABLE, FAILED
        }

        public static Result success() {
            return new Result(Status.SUCCESS, "ok");
        }

        public static Result unavailable(String detail) {
            return new Result(Status.UNAVAILABLE, detail);
        }

        public static Result failed(String detail) {
            return new Result(Status.FAILED, detail);
        }
    }
}
