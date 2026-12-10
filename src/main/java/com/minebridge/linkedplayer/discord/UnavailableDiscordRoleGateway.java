package com.minebridge.linkedplayer.discord;

import java.util.concurrent.CompletableFuture;

/**
 * Production role gateway used until MineBridge Core exposes a real
 * guild-administration API to extensions. It never pretends success:
 * every operation returns UNAVAILABLE, which callers audit and surface.
 */
public final class UnavailableDiscordRoleGateway implements DiscordRoleGateway {
    public static final String UNAVAILABLE_REASON =
        "MineBridge Core does not expose Discord role management to extensions";

    @Override
    public CompletableFuture<Result> grantRole(long guildId, long roleId, String discordUserId) {
        return CompletableFuture.completedFuture(Result.unavailable(UNAVAILABLE_REASON));
    }

    @Override
    public CompletableFuture<Result> removeRole(long guildId, long roleId, String discordUserId) {
        return CompletableFuture.completedFuture(Result.unavailable(UNAVAILABLE_REASON));
    }
}
