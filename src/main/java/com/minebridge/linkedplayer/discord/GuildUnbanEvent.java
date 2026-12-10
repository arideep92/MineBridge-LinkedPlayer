package com.minebridge.linkedplayer.discord;

/** A Discord guild unban observed for the configured guild. */
public record GuildUnbanEvent(long guildId, String discordUserId) {
}
