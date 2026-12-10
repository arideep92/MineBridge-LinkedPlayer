package com.minebridge.linkedplayer.discord;

import java.util.concurrent.CompletableFuture;

/**
 * Extension-side boundary for Discord role assignment/removal.
 *
 * <p>MineBridge Core's public API currently exposes no role-mutation
 * capability, so the production implementation is
 * {@link UnavailableDiscordRoleGateway}, which always returns an explicit
 * {@link Result.Status#UNAVAILABLE}. Implementations must be idempotent:
 * granting a role the member already holds, or removing one they do not
 * hold, must report {@link Result.Status#SUCCESS}.
 */
public interface DiscordRoleGateway {

    CompletableFuture<Result> grantRole(long guildId, long roleId, String discordUserId);

    CompletableFuture<Result> removeRole(long guildId, long roleId, String discordUserId);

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
