package com.minebridge.linkedplayer.storage;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class AuditLogRepository {
    private final DatabaseManager database;

    public AuditLogRepository(DatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    public CompletableFuture<Void> append(
        String eventType,
        String result,
        String discordId,
        String minecraftUuid,
        String actorType,
        String actorId,
        String detail,
        Instant occurredAt) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO audit_log (
                    audit_id, event_type, result, discord_snowflake,
                    minecraft_uuid, actor_type, actor_id, detail, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
                ps.setString(1, UUID.randomUUID().toString());
                ps.setString(2, eventType);
                ps.setString(3, result);
                ps.setString(4, discordId);
                ps.setString(5, minecraftUuid);
                ps.setString(6, actorType);
                ps.setString(7, actorId);
                ps.setString(8, detail != null && detail.length() > 500
                    ? detail.substring(0, 500) : detail);
                ps.setLong(9, occurredAt.getEpochSecond());
                ps.executeUpdate();
            }
            return null;
        });
    }

    public CompletableFuture<List<AuditEntry>> listRecent(int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        int safeOffset = Math.max(0, offset);
        return database.inWriteTransaction(connection -> {
            List<AuditEntry> entries = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement("""
                SELECT audit_id, event_type, result, discord_snowflake,
                       minecraft_uuid, actor_type, actor_id, detail, created_at
                FROM audit_log
                ORDER BY created_at DESC, rowid DESC
                LIMIT ? OFFSET ?
                """)) {
                ps.setInt(1, safeLimit);
                ps.setInt(2, safeOffset);
                try (ResultSet row = ps.executeQuery()) {
                    while (row.next()) {
                        entries.add(map(row));
                    }
                }
            }
            return List.copyOf(entries);
        });
    }

    /** Most recent role-sync outcome for a Discord user, for status display. */
    public CompletableFuture<Optional<AuditEntry>> findLatestRoleSync(String discordId) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                SELECT audit_id, event_type, result, discord_snowflake,
                       minecraft_uuid, actor_type, actor_id, detail, created_at
                FROM audit_log
                WHERE discord_snowflake = ? AND event_type = 'ROLE_SYNC'
                ORDER BY created_at DESC, rowid DESC LIMIT 1
                """)) {
                ps.setString(1, discordId);
                try (ResultSet row = ps.executeQuery()) {
                    return row.next() ? Optional.of(map(row)) : Optional.empty();
                }
            }
        });
    }

    public CompletableFuture<Integer> pruneOlderThan(Instant cutoff) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM audit_log WHERE created_at < ?")) {
                ps.setLong(1, cutoff.getEpochSecond());
                return ps.executeUpdate();
            }
        });
    }

    public CompletableFuture<Long> count() {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log");
                 ResultSet row = ps.executeQuery()) {
                return row.next() ? row.getLong(1) : 0L;
            }
        });
    }

    private static AuditEntry map(ResultSet row) throws java.sql.SQLException {
        return new AuditEntry(
            row.getString("audit_id"),
            row.getString("event_type"),
            row.getString("result"),
            row.getString("discord_snowflake"),
            row.getString("minecraft_uuid"),
            row.getString("actor_type"),
            row.getString("actor_id"),
            row.getString("detail"),
            Instant.ofEpochSecond(row.getLong("created_at")));
    }

    public record AuditEntry(
        String auditId,
        String eventType,
        String result,
        String discordId,
        String minecraftUuid,
        String actorType,
        String actorId,
        String detail,
        Instant createdAt) {
    }
}
