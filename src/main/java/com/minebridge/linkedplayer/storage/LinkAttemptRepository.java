package com.minebridge.linkedplayer.storage;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

public final class LinkAttemptRepository {
    private final DatabaseManager database;

    public LinkAttemptRepository(DatabaseManager database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    public CompletableFuture<Boolean> createPending(
        String attemptId,
        String initiatorDiscordId,
        byte[] codeDigest,
        Instant now,
        Instant codeExpiresAt) {

        return database.inWriteTransaction(connection -> {
            try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO link_attempt (
                    attempt_id, initiator_discord_id, code_digest, state,
                    created_at, code_expires_at
                ) VALUES (?, ?, ?, 'PENDING_CODE', ?, ?)
                """)) {
                insert.setString(1, attemptId);
                insert.setString(2, initiatorDiscordId);
                insert.setBytes(3, codeDigest);
                insert.setLong(4, now.getEpochSecond());
                insert.setLong(5, codeExpiresAt.getEpochSecond());
                return insert.executeUpdate() == 1;
            }
        });
    }

    public CompletableFuture<ClaimResult> claim(
        String attemptId,
        byte[] codeDigest,
        String minecraftUuid,
        String playerName,
        Instant now,
        Instant confirmationExpiresAt) {

        return database.inWriteTransaction(connection -> {
            try (PreparedStatement find = connection.prepareStatement("""
                SELECT initiator_discord_id, state, code_expires_at
                FROM link_attempt
                WHERE attempt_id = ? AND code_digest = ?
                """)) {
                find.setString(1, attemptId);
                find.setBytes(2, codeDigest);
                try (ResultSet row = find.executeQuery()) {
                    if (!row.next()) {
                        return ClaimResult.NOT_FOUND;
                    }
                    if (!"PENDING_CODE".equals(row.getString("state"))) {
                        return ClaimResult.INVALID_STATE;
                    }
                    long codeExpiresAt = row.getLong("code_expires_at");
                    if (row.wasNull() || codeExpiresAt < now.getEpochSecond()) {
                        return ClaimResult.EXPIRED;
                    }
                    String initiator = row.getString("initiator_discord_id");
                    if (mappingExists(connection, "discord_snowflake", initiator)
                        || mappingExists(connection, "minecraft_uuid", minecraftUuid)) {
                        return ClaimResult.CONFLICT;
                    }
                }
            }

            try (PreparedStatement transition = connection.prepareStatement("""
                UPDATE link_attempt
                SET state = 'AWAITING_DISCORD_CONFIRMATION',
                    minecraft_uuid = ?,
                    player_name = ?,
                    claim_time = ?,
                    confirmation_expires_at = ?
                WHERE attempt_id = ?
                  AND state = 'PENDING_CODE'
                  AND code_digest = ?
                """)) {
                transition.setString(1, minecraftUuid);
                transition.setString(2, playerName);
                transition.setLong(3, now.getEpochSecond());
                transition.setLong(4, confirmationExpiresAt.getEpochSecond());
                transition.setString(5, attemptId);
                transition.setBytes(6, codeDigest);
                return transition.executeUpdate() == 1
                    ? ClaimResult.CLAIMED : ClaimResult.CONFLICT;
            }
        });
    }

    public CompletableFuture<ConfirmationResult> confirm(
        String attemptId,
        String actorDiscordId,
        Instant now) {

        return database.inWriteTransaction(connection -> {
            try (PreparedStatement find = connection.prepareStatement("""
                SELECT initiator_discord_id, minecraft_uuid, state,
                       confirmation_expires_at
                FROM link_attempt
                WHERE attempt_id = ?
                """)) {
                find.setString(1, attemptId);
                try (ResultSet row = find.executeQuery()) {
                    if (!row.next()) {
                        return ConfirmationResult.NOT_FOUND;
                    }

                    String initiator = row.getString("initiator_discord_id");
                    if (!actorDiscordId.equals(initiator)) {
                        return ConfirmationResult.UNAUTHORIZED;
                    }

                    String minecraftUuid = row.getString("minecraft_uuid");
                    String state = row.getString("state");

                    if ("LINKED".equals(state)) {
                        if (minecraftUuid == null
                            || !mappingMatches(connection,
                                initiator, minecraftUuid, attemptId)) {
                            return ConfirmationResult.INVALID_STATE;
                        }
                        return ConfirmationResult.ALREADY_LINKED;
                    }
                    if (!"AWAITING_DISCORD_CONFIRMATION".equals(state)) {
                        return ConfirmationResult.INVALID_STATE;
                    }

                    long expiresAt = row.getLong("confirmation_expires_at");
                    if (row.wasNull()
                        || expiresAt < now.getEpochSecond()) {
                        return ConfirmationResult.EXPIRED;
                    }
                    if (minecraftUuid == null
                        || mappingExists(connection, "discord_snowflake",
                            initiator)
                        || mappingExists(connection, "minecraft_uuid",
                            minecraftUuid)) {
                        return ConfirmationResult.CONFLICT;
                    }

                    try (PreparedStatement transition = connection.prepareStatement("""
                        UPDATE link_attempt
                        SET state = 'LINKED'
                        WHERE attempt_id = ?
                          AND state = 'AWAITING_DISCORD_CONFIRMATION'
                          AND initiator_discord_id = ?
                        """)) {
                        transition.setString(1, attemptId);
                        transition.setString(2, actorDiscordId);
                        if (transition.executeUpdate() != 1) {
                            return ConfirmationResult.CONFLICT;
                        }
                    }

                    try (PreparedStatement mapping = connection.prepareStatement("""
                        INSERT INTO permanent_links (
                            discord_snowflake, minecraft_uuid, linked_at
                        ) VALUES (?, ?, ?)
                        """)) {
                        mapping.setString(1, initiator);
                        mapping.setString(2, minecraftUuid);
                        mapping.setLong(3, now.getEpochSecond());
                        mapping.executeUpdate();
                    } catch (SQLException failure) {
                        throw failure;
                    }

                    try (PreparedStatement audit = connection.prepareStatement("""
                        INSERT INTO confirmation_audit (
                            attempt_id, discord_snowflake,
                            minecraft_uuid, confirmed_at
                        ) VALUES (?, ?, ?, ?)
                        """)) {
                        audit.setString(1, attemptId);
                        audit.setString(2, initiator);
                        audit.setString(3, minecraftUuid);
                        audit.setLong(4, now.getEpochSecond());
                        audit.executeUpdate();
                    }

                    return ConfirmationResult.CONFIRMED;
                }
            }
        });
    }

    private static boolean mappingExists(
        java.sql.Connection connection, String column, String value)
        throws SQLException {
        String sql = "SELECT 1 FROM permanent_links WHERE " + column + " = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static boolean mappingMatches(
        java.sql.Connection connection,
        String discordId,
        String minecraftUuid,
        String attemptId) throws SQLException {
        try (PreparedStatement mapping = connection.prepareStatement("""
            SELECT 1 FROM permanent_links
            WHERE discord_snowflake = ? AND minecraft_uuid = ?
            """);
             PreparedStatement audit = connection.prepareStatement("""
            SELECT 1 FROM confirmation_audit
            WHERE attempt_id = ? AND discord_snowflake = ?
              AND minecraft_uuid = ?
            """)) {
            mapping.setString(1, discordId);
            mapping.setString(2, minecraftUuid);
            audit.setString(1, attemptId);
            audit.setString(2, discordId);
            audit.setString(3, minecraftUuid);
            try (ResultSet mappingRow = mapping.executeQuery();
                 ResultSet auditRow = audit.executeQuery()) {
                return mappingRow.next() && auditRow.next();
            }
        }
    }

    public enum ConfirmationResult {
        CONFIRMED,
        ALREADY_LINKED,
        UNAUTHORIZED,
        EXPIRED,
        INVALID_STATE,
        CONFLICT,
        NOT_FOUND
    }

    public enum ClaimResult {
        CLAIMED,
        NOT_FOUND,
        EXPIRED,
        INVALID_STATE,
        CONFLICT
    }
}
