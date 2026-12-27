package com.minebridge.linkedplayer.storage;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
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

        if (codeDigest == null || codeDigest.length != 32) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Code digest must contain 32 bytes"));
        }
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            try (PreparedStatement linked = connection.prepareStatement("""
                SELECT 1 FROM permanent_links WHERE discord_snowflake = ?
                """)) {
                linked.setString(1, initiatorDiscordId);
                try (ResultSet row = linked.executeQuery()) {
                    if (row.next()) {
                        return false;
                    }
                }
            }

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
            } catch (SQLException failure) {
                if (isConstraintViolation(failure)) {
                    return false;
                }
                throw failure;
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
            if (codeDigest == null || codeDigest.length != 32) {
                return ClaimResult.NOT_FOUND;
            }
            expireDueAttempts(connection, now.getEpochSecond());

            byte[] storedDigest;
            String initiator;
            String state;
            long codeExpiresAt;
            try (PreparedStatement find = connection.prepareStatement("""
                SELECT initiator_discord_id, state, code_expires_at, code_digest
                FROM link_attempt
                WHERE attempt_id = ?
                """)) {
                find.setString(1, attemptId);
                try (ResultSet row = find.executeQuery()) {
                    if (!row.next()) {
                        return ClaimResult.NOT_FOUND;
                    }
                    initiator = row.getString("initiator_discord_id");
                    state = row.getString("state");
                    codeExpiresAt = row.getLong("code_expires_at");
                    storedDigest = row.getBytes("code_digest");
                }
            }
            if (storedDigest == null || storedDigest.length != 32
                || !MessageDigest.isEqual(storedDigest, codeDigest)) {
                return ClaimResult.NOT_FOUND;
            }
            if ("EXPIRED".equals(state)) {
                return ClaimResult.EXPIRED;
            }
            if (!"PENDING_CODE".equals(state)) {
                return ClaimResult.INVALID_STATE;
            }
            if (codeExpiresAt < now.getEpochSecond()) {
                return ClaimResult.EXPIRED;
            }
            if (mappingExists(connection, "discord_snowflake", initiator)
                || mappingExists(connection, "minecraft_uuid", minecraftUuid)) {
                return ClaimResult.CONFLICT;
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
                """)) {
                transition.setString(1, minecraftUuid);
                transition.setString(2, playerName);
                transition.setLong(3, now.getEpochSecond());
                transition.setLong(4, confirmationExpiresAt.getEpochSecond());
                transition.setString(5, attemptId);
                try {
                    return transition.executeUpdate() == 1
                        ? ClaimResult.CLAIMED : ClaimResult.CONFLICT;
                } catch (SQLException failure) {
                    if (isConstraintViolation(failure)) {
                        return ClaimResult.CONFLICT;
                    }
                    throw failure;
                }
            }
        });
    }

    private static boolean isConstraintViolation(SQLException failure) {
        // SQLITE_CONSTRAINT_UNIQUE = 2067. Do not mask NOT NULL, CHECK, PRIMARY KEY, or FK errors.
        if (failure instanceof org.sqlite.SQLiteException sqliteException) {
            return sqliteException.getResultCode().code == 2067;
        }
        return failure.getErrorCode() == 2067;
    }

    private static void expireDueAttempts(
        java.sql.Connection connection, long nowEpochSecond) throws SQLException {
        try (PreparedStatement expirePending = connection.prepareStatement("""
            UPDATE link_attempt
            SET state = 'EXPIRED'
            WHERE state = 'PENDING_CODE'
              AND (code_expires_at IS NULL OR code_expires_at <= ?)
            """);
             PreparedStatement expireAwaiting = connection.prepareStatement("""
            UPDATE link_attempt
            SET state = 'EXPIRED'
            WHERE state = 'AWAITING_DISCORD_CONFIRMATION'
              AND (confirmation_expires_at IS NULL
                   OR confirmation_expires_at <= ?)
            """)) {
            expirePending.setLong(1, nowEpochSecond);
            expirePending.executeUpdate();
            expireAwaiting.setLong(1, nowEpochSecond);
            expireAwaiting.executeUpdate();
        }
    }

    public CompletableFuture<ConfirmationResult> confirmByDiscord(
        String discordId,
        java.util.function.Supplier<Instant> nowSupplier) {
        return database.inWriteTransaction(connection -> {
            Instant now = nowSupplier.get();
            String attemptId = null;
            try (PreparedStatement findActive = connection.prepareStatement("""
                SELECT attempt_id
                FROM link_attempt
                WHERE initiator_discord_id = ?
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                findActive.setString(1, discordId);
                try (ResultSet row = findActive.executeQuery()) {
                    if (row.next()) {
                        attemptId = row.getString("attempt_id");
                    }
                }
            }
            expireDueAttempts(connection, now.getEpochSecond());
            if (attemptId == null) {
                return mappingExists(connection, "discord_snowflake", discordId)
                    ? ConfirmationResult.ALREADY_LINKED
                    : ConfirmationResult.NOT_FOUND;
            }
            return confirmAttemptInTransaction(connection, attemptId, discordId, now);
        });
    }

    public CompletableFuture<ConfirmationResult> confirm(
        String attemptId,
        String actorDiscordId,
        Instant now) {

        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            return confirmAttemptInTransaction(connection, attemptId, actorDiscordId, now);
        });
    }

    private ConfirmationResult confirmAttemptInTransaction(
        Connection connection,
        String attemptId,
        String actorDiscordId,
        Instant now) throws SQLException {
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

                    if ("EXPIRED".equals(state)) {
                        return ConfirmationResult.EXPIRED;
                    }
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

    public CompletableFuture<ClaimResult> claimByDigest(
        byte[] codeDigest,
        String minecraftUuid,
        String playerName,
        Instant now,
        Instant confirmationExpiresAt) {

        return database.inWriteTransaction(connection -> {
            if (codeDigest == null || codeDigest.length != 32) {
                return ClaimResult.NOT_FOUND;
            }
            expireDueAttempts(connection, now.getEpochSecond());

            String attemptId;
            byte[] storedDigest;
            String initiator;
            String state;
            long codeExpiresAt;
            try (PreparedStatement find = connection.prepareStatement("""
                SELECT attempt_id, initiator_discord_id, state, code_expires_at, code_digest
                FROM link_attempt
                WHERE code_digest = ?
                """)) {
                find.setBytes(1, codeDigest);
                try (ResultSet row = find.executeQuery()) {
                    if (!row.next()) {
                        return ClaimResult.NOT_FOUND;
                    }
                    attemptId = row.getString("attempt_id");
                    initiator = row.getString("initiator_discord_id");
                    state = row.getString("state");
                    codeExpiresAt = row.getLong("code_expires_at");
                    storedDigest = row.getBytes("code_digest");
                }
            }
            if (storedDigest == null || storedDigest.length != 32
                || !MessageDigest.isEqual(storedDigest, codeDigest)) {
                return ClaimResult.NOT_FOUND;
            }
            return completeClaim(connection, attemptId, initiator, state, codeExpiresAt,
                minecraftUuid, playerName, now, confirmationExpiresAt);
        });
    }

    private ClaimResult completeClaim(
        Connection connection,
        String attemptId,
        String initiator,
        String state,
        long codeExpiresAt,
        String minecraftUuid,
        String playerName,
        Instant now,
        Instant confirmationExpiresAt) throws SQLException {
        if ("EXPIRED".equals(state)) {
            return ClaimResult.EXPIRED;
        }
        if (!"PENDING_CODE".equals(state)) {
            return ClaimResult.INVALID_STATE;
        }
        if (codeExpiresAt < now.getEpochSecond()) {
            return ClaimResult.EXPIRED;
        }
        if (mappingExists(connection, "discord_snowflake", initiator)
            || mappingExists(connection, "minecraft_uuid", minecraftUuid)) {
            return ClaimResult.CONFLICT;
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
            """)) {
            transition.setString(1, minecraftUuid);
            transition.setString(2, playerName);
            transition.setLong(3, now.getEpochSecond());
            transition.setLong(4, confirmationExpiresAt.getEpochSecond());
            transition.setString(5, attemptId);
            try {
                return transition.executeUpdate() == 1
                    ? ClaimResult.CLAIMED : ClaimResult.CONFLICT;
            } catch (SQLException failure) {
                if (isConstraintViolation(failure)) {
                    return ClaimResult.CONFLICT;
                }
                throw failure;
            }
        }
    }

    /**
     * Read-only lookup of the Minecraft UUID for a specific non-expired pending confirmation
     * attempt owned by {@code discordId}, without mutating expired rows.
     */
    public CompletableFuture<Optional<String>> findUnexpiredMinecraftUuidForConfirmAttempt(
        String attemptId,
        String discordId,
        Instant now) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT minecraft_uuid
                FROM link_attempt
                WHERE attempt_id = ?
                  AND initiator_discord_id = ?
                  AND state = 'AWAITING_DISCORD_CONFIRMATION'
                  AND confirmation_expires_at > ?
                """)) {
                statement.setString(1, attemptId);
                statement.setString(2, discordId);
                statement.setLong(3, now.getEpochSecond());
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    return Optional.ofNullable(row.getString("minecraft_uuid"));
                }
            }
        });
    }

    /**
     * Read-only lookup of the Minecraft UUID for a non-expired pending confirmation
     * attempt owned by {@code discordId}, without mutating expired rows.
     */
    public CompletableFuture<Optional<String>> findUnexpiredMinecraftUuidForConfirm(
        String discordId,
        Instant now) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT minecraft_uuid
                FROM link_attempt
                WHERE initiator_discord_id = ?
                  AND state = 'AWAITING_DISCORD_CONFIRMATION'
                  AND confirmation_expires_at > ?
                """)) {
                statement.setString(1, discordId);
                statement.setLong(2, now.getEpochSecond());
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    return Optional.ofNullable(row.getString("minecraft_uuid"));
                }
            }
        });
    }

    public CompletableFuture<Optional<ActiveAttempt>> findActiveAttemptByDiscord(
        String discordId,
        Instant now) {
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT attempt_id, initiator_discord_id, minecraft_uuid, player_name,
                       state, created_at, code_expires_at, confirmation_expires_at
                FROM link_attempt
                WHERE initiator_discord_id = ?
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                statement.setString(1, discordId);
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    long codeExp = row.getLong("code_expires_at");
                    Instant codeExpiresAt = row.wasNull() ? null : Instant.ofEpochSecond(codeExp);
                    long confExp = row.getLong("confirmation_expires_at");
                    Instant confirmationExpiresAt = row.wasNull() ? null : Instant.ofEpochSecond(confExp);
                    return Optional.of(new ActiveAttempt(
                        row.getString("attempt_id"),
                        row.getString("initiator_discord_id"),
                        row.getString("minecraft_uuid"),
                        row.getString("player_name"),
                        row.getString("state"),
                        Instant.ofEpochSecond(row.getLong("created_at")),
                        codeExpiresAt,
                        confirmationExpiresAt));
                }
            }
        });
    }

    public CompletableFuture<Optional<PermanentLink>> findLinkByDiscord(String discordId) {
        return findLinkByColumn("discord_snowflake", discordId);
    }

    public CompletableFuture<Optional<PermanentLink>> findLinkByUuid(String minecraftUuid) {
        return findLinkByColumn("minecraft_uuid", minecraftUuid);
    }

    private CompletableFuture<Optional<PermanentLink>> findLinkByColumn(String column, String value) {
        return database.inWriteTransaction(connection -> {
            String sql = "SELECT discord_snowflake, minecraft_uuid, linked_at FROM permanent_links WHERE " + column + " = ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, value);
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new PermanentLink(
                        row.getString("discord_snowflake"),
                        row.getString("minecraft_uuid"),
                        Instant.ofEpochSecond(row.getLong("linked_at"))));
                }
            }
        });
    }

    public CompletableFuture<Integer> cancelActiveForDiscord(String discordId, Instant now) {
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE link_attempt
                SET state = 'CANCELLED'
                WHERE initiator_discord_id = ?
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                statement.setString(1, discordId);
                return statement.executeUpdate();
            }
        });
    }

    public CompletableFuture<Integer> cancelActiveForUuid(String minecraftUuid, Instant now) {
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE link_attempt
                SET state = 'CANCELLED'
                WHERE minecraft_uuid = ?
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                statement.setString(1, minecraftUuid);
                return statement.executeUpdate();
            }
        });
    }

    public CompletableFuture<UnlinkResult> unlinkByDiscord(
        String discordId,
        String actorType,
        String actorId,
        String reason,
        Instant now) {
        return unlinkByColumn("discord_snowflake", discordId, actorType, actorId, reason, now);
    }

    public CompletableFuture<UnlinkResult> unlinkByUuid(
        String minecraftUuid,
        String actorType,
        String actorId,
        String reason,
        Instant now) {
        return unlinkByColumn("minecraft_uuid", minecraftUuid, actorType, actorId, reason, now);
    }

    private CompletableFuture<UnlinkResult> unlinkByColumn(
        String column,
        String value,
        String actorType,
        String actorId,
        String reason,
        Instant now) {
        return database.inWriteTransaction(connection -> {
            String discordId = null;
            String minecraftUuid = null;
            String selectSql = "SELECT discord_snowflake, minecraft_uuid FROM permanent_links WHERE " + column + " = ?";
            try (PreparedStatement find = connection.prepareStatement(selectSql)) {
                find.setString(1, value);
                try (ResultSet row = find.executeQuery()) {
                    if (row.next()) {
                        discordId = row.getString("discord_snowflake");
                        minecraftUuid = row.getString("minecraft_uuid");
                    }
                }
            }

            if (discordId == null) {
                String cancelColumn = "discord_snowflake".equals(column)
                    ? "initiator_discord_id" : "minecraft_uuid";
                int cancelled;
                try (PreparedStatement cancel = connection.prepareStatement("""
                    UPDATE link_attempt
                    SET state = 'CANCELLED'
                    WHERE %s = ?
                      AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                    """.formatted(cancelColumn))) {
                    cancel.setString(1, value);
                    cancelled = cancel.executeUpdate();
                }
                return cancelled > 0
                    ? UnlinkResult.CANCELLED_ACTIVE_ONLY
                    : UnlinkResult.NOT_LINKED;
            }

            try (PreparedStatement delete = connection.prepareStatement("""
                DELETE FROM permanent_links
                WHERE discord_snowflake = ?
                  AND minecraft_uuid = ?
                """)) {
                delete.setString(1, discordId);
                delete.setString(2, minecraftUuid);
                if (delete.executeUpdate() != 1) {
                    return UnlinkResult.NOT_LINKED;
                }
            }

            try (PreparedStatement cancel = connection.prepareStatement("""
                UPDATE link_attempt
                SET state = 'CANCELLED'
                WHERE (initiator_discord_id = ? OR minecraft_uuid = ?)
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                cancel.setString(1, discordId);
                cancel.setString(2, minecraftUuid);
                cancel.executeUpdate();
            }

            try (PreparedStatement audit = connection.prepareStatement("""
                INSERT INTO unlink_audit (
                    audit_id, discord_snowflake, minecraft_uuid,
                    actor_type, actor_id, unlinked_at, reason
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
                audit.setString(1, UUID.randomUUID().toString());
                audit.setString(2, discordId);
                audit.setString(3, minecraftUuid);
                audit.setString(4, actorType);
                audit.setString(5, actorId);
                audit.setLong(6, now.getEpochSecond());
                audit.setString(7, reason);
                audit.executeUpdate();
            }

            return UnlinkResult.UNLINKED;
        });
    }

// --- Minecraft-first linking (schema v3) ---

    public enum McCreateResult {
        CREATED, CONFLICT, CODE_COLLISION
    }

    /**
     * Creates a Minecraft-initiated pending attempt. The Discord initiator is
     * unknown until that user enters the code, so initiator_discord_id is NULL.
     * A digest-collision (unique code_digest) is reported distinctly so the
     * caller can regenerate; an already-linked/already-active Minecraft
     * account is a plain CONFLICT.
     */
    public CompletableFuture<McCreateResult> createPendingForMinecraft(
        String attemptId,
        String minecraftUuid,
        String playerName,
        byte[] codeDigest,
        Instant now,
        Instant codeExpiresAt) {
        if (codeDigest == null || codeDigest.length != 32) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Code digest must contain 32 bytes"));
        }
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            if (mappingExists(connection, "minecraft_uuid", minecraftUuid)) {
                return McCreateResult.CONFLICT;
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO link_attempt (
                    attempt_id, initiator_discord_id, minecraft_uuid, player_name,
                    code_digest, state, created_at, code_expires_at, code_entry_failures
                ) VALUES (?, NULL, ?, ?, ?, 'PENDING_CODE', ?, ?, 0)
                """)) {
                insert.setString(1, attemptId);
                insert.setString(2, minecraftUuid);
                insert.setString(3, playerName);
                insert.setBytes(4, codeDigest);
                insert.setLong(5, now.getEpochSecond());
                insert.setLong(6, codeExpiresAt.getEpochSecond());
                if (insert.executeUpdate() != 1) {
                    return McCreateResult.CONFLICT;
                }
                return McCreateResult.CREATED;
            } catch (SQLException failure) {
                if (isConstraintViolation(failure)) {
                    String msg = failure.getMessage() == null ? "" : failure.getMessage();
                    return msg.contains("code_digest")
                        ? McCreateResult.CODE_COLLISION : McCreateResult.CONFLICT;
                }
                throw failure;
            }
        });
    }

    public enum CodeEntryOutcome {
        ENTERED, NOT_FOUND, EXPIRED, INVALID_STATE, CONFLICT, ALREADY_LINKED,
        TOO_MANY_FAILURES
    }

    public record CodeEntryResult(
        CodeEntryOutcome outcome,
        String attemptId,
        String minecraftUuid,
        String playerName,
        Instant confirmationExpiresAt) {
        static CodeEntryResult of(CodeEntryOutcome outcome) {
            return new CodeEntryResult(outcome, null, null, null, null);
        }
    }

    /**
     * Binds a Minecraft-initiated pending attempt to the Discord user who
     * entered its code and moves it to AWAITING_DISCORD_CONFIRMATION.
     * Digest-matched entries that are rejected for conflict reasons count
     * against the per-code failure budget; exhausting it cancels the attempt
     * so the code can never be entered again.
     */
    public CompletableFuture<CodeEntryResult> enterCodeByDigest(
        byte[] codeDigest,
        String discordId,
        Instant now,
        Instant confirmationExpiresAt,
        int maxFailuresPerCode) {
        return database.inWriteTransaction(connection -> {
            if (codeDigest == null || codeDigest.length != 32) {
                return CodeEntryResult.of(CodeEntryOutcome.NOT_FOUND);
            }
            expireDueAttempts(connection, now.getEpochSecond());
            if (mappingExists(connection, "discord_snowflake", discordId)) {
                return CodeEntryResult.of(CodeEntryOutcome.ALREADY_LINKED);
            }
            String attemptId;
            String state;
            String minecraftUuid;
            String playerName;
            int failures;
            try (PreparedStatement find = connection.prepareStatement("""
                SELECT attempt_id, state, minecraft_uuid, player_name, code_entry_failures
                FROM link_attempt WHERE code_digest = ?
                """)) {
                find.setBytes(1, codeDigest);
                try (ResultSet row = find.executeQuery()) {
                    if (!row.next()) {
                        return CodeEntryResult.of(CodeEntryOutcome.NOT_FOUND);
                    }
                    attemptId = row.getString("attempt_id");
                    state = row.getString("state");
                    minecraftUuid = row.getString("minecraft_uuid");
                    playerName = row.getString("player_name");
                    failures = row.getInt("code_entry_failures");
                }
            }
            if ("EXPIRED".equals(state)) {
                return CodeEntryResult.of(CodeEntryOutcome.EXPIRED);
            }
            if (!"PENDING_CODE".equals(state)) {
                // Already entered, linked, or cancelled: codes are single-use.
                return CodeEntryResult.of(CodeEntryOutcome.INVALID_STATE);
            }
            boolean conflict = minecraftUuid == null
                || mappingExists(connection, "minecraft_uuid", minecraftUuid)
                || hasActiveAttemptForDiscord(connection, discordId);
            if (conflict) {
                return CodeEntryResult.of(registerCodeEntryFailure(
                    connection, attemptId, failures, maxFailuresPerCode));
            }
            int updated;
            try (PreparedStatement update = connection.prepareStatement("""
                UPDATE link_attempt
                SET initiator_discord_id = ?,
                    state = 'AWAITING_DISCORD_CONFIRMATION',
                    confirmation_expires_at = ?
                WHERE attempt_id = ? AND state = 'PENDING_CODE'
                  AND initiator_discord_id IS NULL
                """)) {
                update.setString(1, discordId);
                update.setLong(2, confirmationExpiresAt.getEpochSecond());
                update.setString(3, attemptId);
                updated = update.executeUpdate();
            }
            if (updated != 1) {
                return CodeEntryResult.of(CodeEntryOutcome.CONFLICT);
            }
            return new CodeEntryResult(CodeEntryOutcome.ENTERED, attemptId,
                minecraftUuid, playerName, confirmationExpiresAt);
        });
    }

    private static boolean hasActiveAttemptForDiscord(Connection connection, String discordId)
        throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
            SELECT 1 FROM link_attempt
            WHERE initiator_discord_id = ?
              AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
            """)) {
            ps.setString(1, discordId);
            try (ResultSet row = ps.executeQuery()) {
                return row.next();
            }
        }
    }

    private static CodeEntryOutcome registerCodeEntryFailure(
        Connection connection, String attemptId, int failures, int maxFailuresPerCode)
        throws SQLException {
        int updated = failures + 1;
        boolean exhaust = maxFailuresPerCode > 0 && updated >= maxFailuresPerCode;
        try (PreparedStatement ps = connection.prepareStatement(exhaust
            ? "UPDATE link_attempt SET code_entry_failures = ?, state = 'CANCELLED' WHERE attempt_id = ?"
            : "UPDATE link_attempt SET code_entry_failures = ? WHERE attempt_id = ?")) {
            ps.setInt(1, updated);
            ps.setString(2, attemptId);
            ps.executeUpdate();
        }
        return exhaust ? CodeEntryOutcome.TOO_MANY_FAILURES : CodeEntryOutcome.CONFLICT;
    }

    public CompletableFuture<Optional<ActiveAttempt>> findActiveAttemptByUuid(
        String minecraftUuid, Instant now) {
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT attempt_id, initiator_discord_id, minecraft_uuid, player_name,
                       state, created_at, code_expires_at, confirmation_expires_at
                FROM link_attempt
                WHERE minecraft_uuid = ?
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                statement.setString(1, minecraftUuid);
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    long codeExp = row.getLong("code_expires_at");
                    Instant codeExpiresAt = row.wasNull() ? null : Instant.ofEpochSecond(codeExp);
                    long confExp = row.getLong("confirmation_expires_at");
                    Instant confirmationExpiresAt = row.wasNull() ? null : Instant.ofEpochSecond(confExp);
                    return Optional.of(new ActiveAttempt(
                        row.getString("attempt_id"),
                        row.getString("initiator_discord_id"),
                        row.getString("minecraft_uuid"),
                        row.getString("player_name"),
                        row.getString("state"),
                        Instant.ofEpochSecond(row.getLong("created_at")),
                        codeExpiresAt,
                        confirmationExpiresAt));
                }
            }
        });
    }

    public record AttemptSnapshot(
        String attemptId,
        String initiatorDiscordId,
        String minecraftUuid,
        String playerName,
        String state,
        Instant confirmationExpiresAt) {
    }

    public CompletableFuture<Optional<AttemptSnapshot>> findAttemptSnapshot(String attemptId) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT attempt_id, initiator_discord_id, minecraft_uuid, player_name,
                       state, confirmation_expires_at
                FROM link_attempt WHERE attempt_id = ?
                """)) {
                statement.setString(1, attemptId);
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    long confExp = row.getLong("confirmation_expires_at");
                    Instant confirmationExpiresAt = row.wasNull() ? null : Instant.ofEpochSecond(confExp);
                    return Optional.of(new AttemptSnapshot(
                        row.getString("attempt_id"),
                        row.getString("initiator_discord_id"),
                        row.getString("minecraft_uuid"),
                        row.getString("player_name"),
                        row.getString("state"),
                        confirmationExpiresAt));
                }
            }
        });
    }

    /** Cancels an active attempt only when {@code discordId} is its initiator. */
    public CompletableFuture<Boolean> cancelAttemptForDiscord(
        String attemptId, String discordId, Instant now) {
        return database.inWriteTransaction(connection -> {
            expireDueAttempts(connection, now.getEpochSecond());
            try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE link_attempt SET state = 'CANCELLED'
                WHERE attempt_id = ? AND initiator_discord_id = ?
                  AND state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """)) {
                ps.setString(1, attemptId);
                ps.setString(2, discordId);
                return ps.executeUpdate() == 1;
            }
        });
    }

    /** Player name recorded for the linked attempt of a Minecraft UUID, if any. */
    public CompletableFuture<Optional<String>> findLinkedPlayerName(String minecraftUuid) {
        return database.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                SELECT player_name FROM link_attempt
                WHERE minecraft_uuid = ? AND state = 'LINKED'
                ORDER BY claim_time DESC LIMIT 1
                """)) {
                ps.setString(1, minecraftUuid);
                try (ResultSet row = ps.executeQuery()) {
                    return row.next() ? Optional.ofNullable(row.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public record PermanentLink(String discordSnowflake, String minecraftUuid, Instant linkedAt) {
    }

    public record ActiveAttempt(
        String attemptId,
        String initiatorDiscordId,
        String minecraftUuid,
        String playerName,
        String state,
        Instant createdAt,
        Instant codeExpiresAt,
        Instant confirmationExpiresAt
    ) {
    }

    public enum UnlinkResult {
        UNLINKED,
        CANCELLED_ACTIVE_ONLY,
        NOT_LINKED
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
