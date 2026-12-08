package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LinkAttemptRepositoryTest {
    @TempDir
    Path tempDir;

    @Test
    void duplicateConfirmationRequiresOriginalActorAndIsIdempotent() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("confirmation.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");

        repository.createPending(
            "attempt-1", "18446744073709551615",
            new byte[]{1, 2, 3}, now, now.plusSeconds(300)).join();

        db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE link_attempt
                SET state = 'AWAITING_DISCORD_CONFIRMATION',
                    minecraft_uuid = 'uuid-1',
                    claim_time = ?,
                    confirmation_expires_at = ?
                WHERE attempt_id = 'attempt-1'
                """)) {
                statement.setLong(1, now.getEpochSecond());
                statement.setLong(2, now.plusSeconds(300).getEpochSecond());
                statement.executeUpdate();
            }
            return null;
        }).join();

        assertEquals(LinkAttemptRepository.ConfirmationResult.UNAUTHORIZED,
            repository.confirm("attempt-1", "wrong-actor", now).join());
        assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
            repository.confirm(
                "attempt-1", "18446744073709551615", now).join());
        assertEquals(LinkAttemptRepository.ConfirmationResult.ALREADY_LINKED,
            repository.confirm(
                "attempt-1", "18446744073709551615", now).join());
        assertEquals(LinkAttemptRepository.ConfirmationResult.UNAUTHORIZED,
            repository.confirm("attempt-1", "wrong-actor", now).join());

        db.shutdown();
    }

    @Test
    void failedUniqueMappingInsertRollsBackAttemptAndAudit() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("rollback-confirm.db"));
        db.initialize();

        db.inWriteTransaction(connection -> {
            connection.prepareStatement("""
                INSERT INTO permanent_links
                (discord_snowflake, minecraft_uuid, linked_at)
                VALUES ('18446744073709551615', 'uuid-other', 1)
                """).execute();
            connection.prepareStatement("""
                INSERT INTO link_attempt (
                    attempt_id, initiator_discord_id, minecraft_uuid,
                    code_digest, state, created_at,
                    confirmation_expires_at
                ) VALUES (
                    'attempt-2', '18446744073709551615', 'uuid-2',
                    X'010203', 'AWAITING_DISCORD_CONFIRMATION', 1, 999
                )
                """).execute();
            return null;
        }).join();

        assertThrows(java.util.concurrent.CompletionException.class,
            () -> db.inWriteTransaction(connection -> {
                connection.prepareStatement("""
                    UPDATE link_attempt
                    SET state = 'LINKED'
                    WHERE attempt_id = 'attempt-2'
                    """).execute();
                connection.prepareStatement("""
                    INSERT INTO permanent_links
                    (discord_snowflake, minecraft_uuid, linked_at)
                    VALUES ('18446744073709551615', 'uuid-2', 2)
                    """).execute();
                connection.prepareStatement("""
                    INSERT INTO confirmation_audit
                    (attempt_id, discord_snowflake, minecraft_uuid, confirmed_at)
                    VALUES ('attempt-2', '18446744073709551615', 'uuid-2', 2)
                    """).execute();
                return null;
            }).join());

        db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT state FROM link_attempt WHERE attempt_id = 'attempt-2'");
                 var result = statement.executeQuery()) {
                result.next();
                assertEquals("AWAITING_DISCORD_CONFIRMATION",
                    result.getString("state"));
            }
            try (var statement = connection.prepareStatement(
                "SELECT count(*) FROM confirmation_audit "
                    + "WHERE attempt_id = 'attempt-2'");
                 var result = statement.executeQuery()) {
                result.next();
                assertEquals(0, result.getInt(1));
            }
            return null;
        }).join();

        db.shutdown();
    }
}
