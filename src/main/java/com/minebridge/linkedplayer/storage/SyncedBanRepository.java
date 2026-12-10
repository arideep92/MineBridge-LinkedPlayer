package com.minebridge.linkedplayer.storage;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Records Minecraft bans this extension created via Discord ban
 * synchronization. Ownership rows are what allow automatic unban to remove
 * only bans this extension itself created — never manual bans.
 */
public final class SyncedBanRepository {
    private final DatabaseManager database;

    public SyncedBanRepository(DatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    public CompletableFuture<Void> recordBan(
        String discordId,
        String minecraftUuid,
        String guildId,
        String reason,
        String source,
        Instant now) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO synced_bans (
                    discord_snowflake, minecraft_uuid, guild_id, reason, source,
                    created_at, removed_at
                ) VALUES (?, ?, ?, ?, ?, ?, NULL)
                ON CONFLICT(discord_snowflake, minecraft_uuid, guild_id) DO UPDATE SET
                    reason = excluded.reason,
                    source = excluded.source,
                    created_at = excluded.created_at,
                    removed_at = NULL
                """)) {
                ps.setString(1, discordId);
                ps.setString(2, minecraftUuid);
                ps.setString(3, guildId);
                ps.setString(4, reason);
                ps.setString(5, source);
                ps.setLong(6, now.getEpochSecond());
                ps.executeUpdate();
            }
            return null;
        });
    }

    public CompletableFuture<Optional<SyncedBan>> findActive(
        String discordId, String minecraftUuid, String guildId) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                SELECT discord_snowflake, minecraft_uuid, guild_id, reason, source,
                       created_at, removed_at
                FROM synced_bans
                WHERE discord_snowflake = ? AND minecraft_uuid = ?
                  AND guild_id = ? AND removed_at IS NULL
                """)) {
                ps.setString(1, discordId);
                ps.setString(2, minecraftUuid);
                ps.setString(3, guildId);
                try (ResultSet row = ps.executeQuery()) {
                    return row.next() ? Optional.of(map(row)) : Optional.empty();
                }
            }
        });
    }

    public CompletableFuture<Integer> markRemoved(
        String discordId, String minecraftUuid, String guildId, Instant now) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE synced_bans SET removed_at = ?
                WHERE discord_snowflake = ? AND minecraft_uuid = ?
                  AND guild_id = ? AND removed_at IS NULL
                """)) {
                ps.setLong(1, now.getEpochSecond());
                ps.setString(2, discordId);
                ps.setString(3, minecraftUuid);
                ps.setString(4, guildId);
                return ps.executeUpdate();
            }
        });
    }

    private static SyncedBan map(ResultSet row) throws java.sql.SQLException {
        long removed = row.getLong("removed_at");
        return new SyncedBan(
            row.getString("discord_snowflake"),
            row.getString("minecraft_uuid"),
            row.getString("guild_id"),
            row.getString("reason"),
            row.getString("source"),
            Instant.ofEpochSecond(row.getLong("created_at")),
            row.wasNull() ? null : Instant.ofEpochSecond(removed));
    }

    public record SyncedBan(
        String discordId,
        String minecraftUuid,
        String guildId,
        String reason,
        String source,
        Instant createdAt,
        Instant removedAt) {
    }
}
