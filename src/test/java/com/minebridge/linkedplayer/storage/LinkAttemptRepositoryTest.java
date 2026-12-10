package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
            new byte[32], now, now.plusSeconds(300)).join();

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
    void concurrentConfirmationCommitsOneMappingAndTreatsReplayAsIdempotent()
        throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("concurrent-confirmation.db"))) {
            db.initialize();
            LinkAttemptRepository repository = new LinkAttemptRepository(db);
            Instant now = Instant.parse("2026-12-10T00:00:00Z");
            byte[] digest = new byte[32];
            assertTrue(repository.createPending("attempt-concurrent-confirm", "100000000000000555",
                digest, now, now.plusSeconds(300)).get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
                repository.claim("attempt-concurrent-confirm", digest, "uuid-confirm",
                    "Player", now, now.plusSeconds(300)).get(5, TimeUnit.SECONDS));

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            var callers = Executors.newFixedThreadPool(2);
            try {
                var first = callers.submit(() -> {
                    ready.countDown();
                    start.await();
                    return repository.confirm("attempt-concurrent-confirm",
                        "100000000000000555", now.plusSeconds(1)).get(5, TimeUnit.SECONDS);
                });
                var second = callers.submit(() -> {
                    ready.countDown();
                    start.await();
                    return repository.confirm("attempt-concurrent-confirm",
                        "100000000000000555", now.plusSeconds(1)).get(5, TimeUnit.SECONDS);
                });
                assertTrue(ready.await(2, TimeUnit.SECONDS));
                start.countDown();
                var results = List.of(first.get(7, TimeUnit.SECONDS),
                    second.get(7, TimeUnit.SECONDS));
                assertEquals(1, results.stream()
                    .filter(result -> result == LinkAttemptRepository.ConfirmationResult.CONFIRMED)
                    .count(), results.toString());
                assertEquals(1, results.stream()
                    .filter(result -> result == LinkAttemptRepository.ConfirmationResult.ALREADY_LINKED)
                    .count(), results.toString());
                assertEquals(1, db.inWriteTransaction(connection -> {
                    try (var query = connection.prepareStatement(
                        "SELECT COUNT(*) FROM permanent_links WHERE discord_snowflake = ?");
                    ) {
                        query.setString(1, "100000000000000555");
                        try (var row = query.executeQuery()) {
                            row.next();
                            return row.getInt(1);
                        }
                    }
                }).get(5, TimeUnit.SECONDS));
            } finally {
                callers.shutdownNow();
            }
        }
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
                    zeroblob(32), 'AWAITING_DISCORD_CONFIRMATION', 1, 999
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

    @Test
    void linkedDiscordCannotCreateAnotherPendingAttempt() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("already-linked.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        String discordId = "discord-linked";

        db.inWriteTransaction(connection -> {
            try (var insert = connection.prepareStatement("""
                INSERT INTO permanent_links
                (discord_snowflake, minecraft_uuid, linked_at)
                VALUES (?, ?, ?)
                """)) {
                insert.setString(1, discordId);
                insert.setString(2, "uuid-existing");
                insert.setLong(3, now.getEpochSecond());
                insert.executeUpdate();
            }
            return null;
        }).join();

        assertFalse(repository.createPending(
            "attempt-linked", discordId, new byte[32], now, now.plusSeconds(300)).join());
        int attempts = db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT count(*) FROM link_attempt");
                 var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }).join();
        assertEquals(0, attempts);
        db.shutdown();
    }

    @Test
    void duplicateUuidClaimLeavesTheSecondAttemptPending() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("duplicate-claim.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] firstDigest = new byte[32];
        byte[] secondDigest = new byte[32];
        secondDigest[0] = 1;
        repository.createPending(
            "attempt-first", "discord-first", firstDigest, now, now.plusSeconds(300)).join();
        repository.createPending(
            "attempt-second", "discord-second", secondDigest, now, now.plusSeconds(300)).join();

        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-first", firstDigest, "uuid-shared", "one",
                now, now.plusSeconds(300)).join());
        assertEquals(LinkAttemptRepository.ClaimResult.CONFLICT,
            repository.claim("attempt-second", secondDigest, "uuid-shared", "two",
                now, now.plusSeconds(300)).join());
        assertEquals("AWAITING_DISCORD_CONFIRMATION",
            stateOf(db, "attempt-first"));
        assertEquals("PENDING_CODE", stateOf(db, "attempt-second"));
        db.shutdown();
    }

    @Test
    void concurrentClaimsForOneUuidAllowExactlyOneClaim() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("concurrent-claim.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] firstDigest = new byte[32];
        byte[] secondDigest = new byte[32];
        secondDigest[0] = 2;
        repository.createPending(
            "attempt-concurrent-1", "discord-concurrent-1",
            firstDigest, now, now.plusSeconds(300)).join();
        repository.createPending(
            "attempt-concurrent-2", "discord-concurrent-2",
            secondDigest, now, now.plusSeconds(300)).join();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var callers = Executors.newFixedThreadPool(2);
        try {
            var first = callers.submit(() -> {
                ready.countDown();
                start.await();
                return repository.claim("attempt-concurrent-1", firstDigest,
                    "uuid-concurrent", "one", now, now.plusSeconds(300)).join();
            });
            var second = callers.submit(() -> {
                ready.countDown();
                start.await();
                return repository.claim("attempt-concurrent-2", secondDigest,
                    "uuid-concurrent", "two", now, now.plusSeconds(300)).join();
            });

            assertTrue(ready.await(1, TimeUnit.SECONDS));
            start.countDown();
            List<LinkAttemptRepository.ClaimResult> results =
                List.of(first.get(2, TimeUnit.SECONDS), second.get(2, TimeUnit.SECONDS));
            assertEquals(1, results.stream()
                .filter(result -> result == LinkAttemptRepository.ClaimResult.CLAIMED)
                .count());
            assertEquals(1, results.stream()
                .filter(result -> result == LinkAttemptRepository.ClaimResult.CONFLICT)
                .count());
        } finally {
            callers.shutdownNow();
        }
        db.shutdown();
    }

    @Test
    void claimUsesCandidateDigestAndRejectsMismatches() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("digest-claim.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] digest = new byte[32];
        byte[] wrongDigest = new byte[32];
        wrongDigest[0] = 1;
        repository.createPending(
            "attempt-digest", "discord-digest", digest, now, now.plusSeconds(300)).join();

        assertEquals(LinkAttemptRepository.ClaimResult.NOT_FOUND,
            repository.claim("attempt-digest", wrongDigest, "uuid-digest", "name",
                now, now.plusSeconds(300)).join());
        assertEquals("PENDING_CODE", stateOf(db, "attempt-digest"));
        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-digest", digest, "uuid-digest", "name",
                now, now.plusSeconds(300)).join());
        db.shutdown();
    }

    @Test
    void expiredAttemptsReleaseActiveDiscordAndUuidReservations() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("expired-reservations.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] firstDigest = new byte[32];
        byte[] secondDigest = new byte[32];
        secondDigest[0] = 3;
        repository.createPending("attempt-expiring", "discord-expiring",
            firstDigest, now, now.plusSeconds(60)).join();
        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-expiring", firstDigest,
                "uuid-reusable", "first", now, now.plusSeconds(1)).join());

        Instant afterExpiry = now.plusSeconds(2);
        assertTrue(repository.createPending("attempt-replacement", "discord-expiring",
            secondDigest, afterExpiry, afterExpiry.plusSeconds(60)).join());
        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-replacement", secondDigest,
                "uuid-reusable", "second", afterExpiry,
                afterExpiry.plusSeconds(60)).join());
        db.shutdown();
    }

    private static String stateOf(DatabaseManager db, String attemptId) {
        return db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT state FROM link_attempt WHERE attempt_id = ?")) {
                statement.setString(1, attemptId);
                try (var result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new AssertionError("Missing attempt " + attemptId);
                    }
                    return result.getString(1);
                }
            }
        }).join();
    }

    @Test
    void expiredLinkingCodeIsRejected() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("expired-code.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");

        repository.createPending(
            "attempt-expired", "discord-expired", new byte[32],
            now, now.minusSeconds(60)).join();

        assertEquals(LinkAttemptRepository.ClaimResult.EXPIRED,
            repository.claim("attempt-expired", new byte[32],
                "uuid-expired", "expired-name",
                now, now.plusSeconds(300)).join());
        assertEquals("EXPIRED", stateOf(db, "attempt-expired"));

        db.shutdown();
    }

    @Test
    void alreadyClaimedAttemptCannotBeReused() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("already-claimed.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] digest = new byte[32];

        repository.createPending("attempt-used", "discord-used",
            digest, now, now.plusSeconds(300)).join();

        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-used", digest, "uuid-used", "used-name",
                now, now.plusSeconds(300)).join());

        // Replaying a valid digest on an already-claimed attempt is rejected as
        // an invalid state transition rather than leaking success.
        assertEquals(LinkAttemptRepository.ClaimResult.INVALID_STATE,
            repository.claim("attempt-used", digest, "uuid-other", "other-name",
                now, now.plusSeconds(300)).join());
        assertEquals("AWAITING_DISCORD_CONFIRMATION", stateOf(db, "attempt-used"));

        // A nonexistent attempt must not be able to claim the same UUID.
        assertEquals(LinkAttemptRepository.ClaimResult.NOT_FOUND,
            repository.claim("no-such-attempt", digest, "uuid-used", "spoof-name",
                now, now.plusSeconds(300)).join());

        db.shutdown();
    }

    @Test
    void linkAttemptCannotBeConfirmedTwice() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("double-confirm.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] digest = new byte[32];

        repository.createPending("attempt-twice", "discord-twice",
            digest, now, now.plusSeconds(300)).join();

        repository.claim("attempt-twice", digest, "uuid-twice", "twist-name",
            now, now.plusSeconds(300)).join();

        assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
            repository.confirm("attempt-twice", "discord-twice", now).join());

        assertEquals(LinkAttemptRepository.ConfirmationResult.ALREADY_LINKED,
            repository.confirm("attempt-twice", "discord-twice", now).join());

        db.shutdown();
    }

    @Test
    void confirmRejectsWrongActor() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("wrong-actor.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] digest = new byte[32];

        repository.createPending("attempt-wrong", "discord-wrong", digest,
            now, now.plusSeconds(300)).join();

        repository.claim("attempt-wrong", digest, "uuid-wrong", "wrong-name",
            now, now.plusSeconds(300)).join();

        assertEquals(LinkAttemptRepository.ConfirmationResult.UNAUTHORIZED,
            repository.confirm("attempt-wrong", "other-discord", now).join());

        assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
            repository.confirm("attempt-wrong", "discord-wrong", now).join());

        db.shutdown();
    }

    @Test
    void expiredConfirmationIsRejected() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("expired-confirm.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] digest = new byte[32];

        repository.createPending("attempt-expired-c", "discord-expired-c",
            digest, now, now.plusSeconds(300)).join();

        repository.claim("attempt-expired-c", digest, "uuid-expired-c", "expired-c-name",
            now, now.plusSeconds(300)).join();

        Instant afterExpiry = now.plusSeconds(301);
        assertEquals(LinkAttemptRepository.ConfirmationResult.EXPIRED,
            repository.confirm("attempt-expired-c", "discord-expired-c", afterExpiry).join());

        db.shutdown();
    }

    @Test
    void confirmRollbackLeavesNoPartialLinkWhenMappingInsertFails() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("confirm-rollback.db"));
        db.initialize();
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");
        byte[] digest = new byte[32];

        // Fail the mapping insert while this temp trigger exists. The trigger
        // fires after confirm() has already set state = 'LINKED' and inserted
        // the audit row, so the enclosing transaction must roll those back.
        db.inWriteTransaction(connection -> {
            connection.prepareStatement("""
                CREATE TEMP TRIGGER fail_confirm_mapping
                BEFORE INSERT ON permanent_links
                BEGIN
                    SELECT RAISE(ABORT, 'simulated mapping insert failure');
                END
                """).execute();
            return null;
        }).join();

        repository.createPending("attempt-rb", "discord-conflicting",
            digest, now, now.plusSeconds(300)).join();
        repository.claim("attempt-rb", digest, "uuid-conflicting", "rb-name",
            now, now.plusSeconds(300)).join();

        assertThrows(java.util.concurrent.CompletionException.class,
            () -> repository.confirm("attempt-rb", "discord-conflicting", now).join());

        // Attempt rolled back to its pre-confirm state.
        assertEquals("AWAITING_DISCORD_CONFIRMATION", stateOf(db, "attempt-rb"));

        // Audit row was rolled back too.
        int audit = db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT count(*) FROM confirmation_audit WHERE attempt_id = 'attempt-rb'");
                 var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }).join();
        assertEquals(0, audit);

        // No permanent mapping was created: rollback removed the partial link.
        int mappings = db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT count(*) FROM permanent_links");
                 var result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }).join();
        assertEquals(0, mappings);

        db.shutdown();
    }

    @Test
    void fullLinkingFlowUsesHmacDigestOfGeneratedCode() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("hmac-flow.db"));
        db.initialize();
        var generator = new com.minebridge.linkedplayer.security.LinkingCodeGenerator();
        var digester = new com.minebridge.linkedplayer.security.HmacDigestService(
            new byte[32]);
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        String discordId = "discord-hmac";
        String minecraftUuid = "uuid-hmac";
        Instant now = Instant.parse("2026-12-08T00:00:00Z");

        String rawCode = generator.generate();
        byte[] digest = digester.digest(rawCode);

        // createPending persists the 32-byte HMAC-SHA256 digest, not the raw code.
        assertTrue(repository.createPending(
            "attempt-hmac", discordId, digest, now, now.plusSeconds(300)).join());

        // The stored value is the digest, never the raw code.
        int rawOccurrences = db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT count(*) FROM link_attempt WHERE code_digest = ?")) {
                statement.setBytes(1, rawCode.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                try (var result = statement.executeQuery()) {
                    result.next();
                    return result.getInt(1);
                }
            }
        }).join();
        assertEquals(0, rawOccurrences);

        // Claiming with the digest derived from the raw code succeeds.
        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-hmac", digest, minecraftUuid, "HmacPlayer",
                now, now.plusSeconds(300)).join());

        // The discord initiator confirms and the permanent mapping is created.
        assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
            repository.confirm("attempt-hmac", discordId, now).join());

        // Verify the resulting permanent Minecraft/Discord mapping in both directions.
        assertEquals(minecraftUuid, mappingValue(db, "minecraft_uuid", discordId));
        assertEquals(discordId, mappingValue(db, "discord_snowflake", minecraftUuid));

        db.shutdown();
    }

    @Test
    void claimingWithWrongHmacDigestIsRejectedAndLeavesAttemptPending() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("hmac-wrong.db"));
        db.initialize();
        var generator = new com.minebridge.linkedplayer.security.LinkingCodeGenerator();
        var digester = new com.minebridge.linkedplayer.security.HmacDigestService(
            new byte[32]);
        LinkAttemptRepository repository = new LinkAttemptRepository(db);
        Instant now = Instant.parse("2026-12-08T00:00:00Z");

        byte[] digest = digester.digest(generator.generate());
        byte[] wrongDigest = new byte[32];
        wrongDigest[0] = 9;

        repository.createPending("attempt-hmac-wrong", "discord-hmac-wrong",
            digest, now, now.plusSeconds(300)).join();

        assertEquals(LinkAttemptRepository.ClaimResult.NOT_FOUND,
            repository.claim("attempt-hmac-wrong", wrongDigest, "uuid-hmac-wrong",
                "name", now, now.plusSeconds(300)).join());
        assertEquals("PENDING_CODE", stateOf(db, "attempt-hmac-wrong"));

        // Correct digest still works afterwards.
        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repository.claim("attempt-hmac-wrong", digest, "uuid-hmac-wrong",
                "name", now, now.plusSeconds(300)).join());

        db.shutdown();
    }

    private static String mappingValue(DatabaseManager db, String column, String keyValue) {
        String sql = "SELECT " + column + " FROM permanent_links WHERE "
            + ("minecraft_uuid".equals(column)
                ? "discord_snowflake = ?" : "minecraft_uuid = ?");
        return db.inWriteTransaction(connection -> {
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, keyValue);
                try (var result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new AssertionError("Missing permanent link for " + keyValue);
                    }
                    return result.getString(1);
                }
            }
        }).join();
    }
}
