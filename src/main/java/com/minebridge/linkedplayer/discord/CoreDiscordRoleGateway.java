package com.minebridge.linkedplayer.discord;

import com.minebridge.api.discord.DiscordOperationStatus;
import com.minebridge.api.discord.DiscordRoleService;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Production {@link DiscordRoleGateway} backed by {@code MineBridge-Core}'s
 * {@link DiscordRoleService}.
 */
public final class CoreDiscordRoleGateway implements DiscordRoleGateway {
    private final DiscordRoleService roleService;

    public CoreDiscordRoleGateway(DiscordRoleService roleService) {
        this.roleService = Objects.requireNonNull(roleService, "roleService");
    }

    @Override
    public CompletableFuture<Result> grantRole(long guildId, long roleId, String discordUserId) {
        return execute(true, guildId, roleId, discordUserId);
    }

    @Override
    public CompletableFuture<Result> removeRole(long guildId, long roleId, String discordUserId) {
        return execute(false, guildId, roleId, discordUserId);
    }

    private CompletableFuture<Result> execute(
            boolean grant, long guildId, long roleId, String discordUserId) {
        long userId;
        try {
            userId = Long.parseLong(discordUserId);
        } catch (NumberFormatException e) {
            return CompletableFuture.completedFuture(Result.failed("Invalid Discord snowflake"));
        }
        CompletableFuture<com.minebridge.api.discord.DiscordOperationResult> call = grant
                ? roleService.grantRole(guildId, roleId, userId)
                : roleService.removeRole(guildId, roleId, userId);
        return call.thenApply(res -> {
            if (res == null) {
                return Result.failed("Core role service returned no result");
            }
            if (res.status() == DiscordOperationStatus.SUCCESS) {
                return Result.success();
            }
            if (res.status() == DiscordOperationStatus.UNAVAILABLE) {
                return Result.unavailable(res.detail() != null ? res.detail() : "Core unavailable");
            }
            String detail = res.status().name()
                    + (res.detail() != null && !res.detail().isBlank() ? ": " + res.detail() : "");
            return Result.failed(detail);
        });
    }
}
