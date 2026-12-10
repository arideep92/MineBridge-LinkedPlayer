package com.minebridge.linkedplayer.discord;

/**
 * A Discord guild ban observed for the configured guild. MineBridge Core
 * currently exposes no guild-ban event API to extensions, so in production
 * no events are delivered; tests drive {@link BanSyncService} with fakes.
 */
public record GuildBanEvent(long guildId, String discordUserId, String reason) {
}
