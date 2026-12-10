package com.minebridge.linkedplayer.storage;

import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkAttemptRepositoryStressTest {
    @TempDir
    Path tempDir;

    @Test
    void noWritesOccurAfterDatabaseClosure() throws Exception {
        Path dbPath = tempDir.resolve("closed-writes.db");
        DatabaseManager db = new DatabaseManager(dbPath);
        db.initialize();
        LinkAttemptRepository repo = new LinkAttemptRepository(db);
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());

        db.close();

        CompletableFuture<Boolean> rejected = repo.createPending(
            "attempt-after-close",
            "discord-1",
            hmac.digest("ABCD-EFGH"),
            Instant.ofEpochSecond(1_000),
            Instant.ofEpochSecond(1_300));

        ExecutionException ex = assertThrows(ExecutionException.class, () -> rejected.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    @Test
    void noTaskExecutesTwiceAndFailedTransactionLeavesNoPartialWrites() throws Exception {
        Path dbPath = tempDir.resolve("tx-integrity.db");
        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            AtomicInteger executions = new AtomicInteger();

            CompletableFuture<Void> failed = db.inWriteTransaction(connection -> {
                executions.incrementAndGet();
                try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO permanent_links (discord_snowflake, minecraft_uuid, linked_at) VALUES (?, ?, ?)")) {
                    insert.setString(1, "discord-tx-1");
                    insert.setString(2, UUID.randomUUID().toString());
                    insert.setLong(3, 1_000L);
                    insert.executeUpdate();
                }
                throw new SQLException("injected transaction failure");
            });

            ExecutionException ex = assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
            assertInstanceOf(SQLException.class, ex.getCause());
            assertEquals(1, executions.get());

            Integer count = db.inWriteTransaction(connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                    "SELECT COUNT(*) FROM permanent_links WHERE discord_snowflake = 'discord-tx-1'");
                     ResultSet rs = query.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(0, count);
        }
    }

    @Test
    void concurrentClaimsPreservePermanentLinkUniqueness() throws Exception {
        Path dbPath = tempDir.resolve("concurrent-claims.db");
        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Instant now = Instant.ofEpochSecond(2_000);
            Instant expires = now.plusSeconds(300);

            int attempts = 6;
            List<byte[]> digests = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                byte[] digest = hmac.digest("CODE-" + i);
                digests.add(digest);
                assertTrue(repo.createPending("att-" + i, "discord-" + i, digest, now, expires)
                    .get(5, TimeUnit.SECONDS));
            }

            UUID sharedUuid = UUID.randomUUID();
            CyclicBarrier barrier = new CyclicBarrier(attempts);
            ExecutorService pool = Executors.newFixedThreadPool(attempts);
            try {
                List<CompletableFuture<LinkAttemptRepository.ClaimResult>> claimFutures = new ArrayList<>();
                for (int i = 0; i < attempts; i++) {
                    final String attemptId = "att-" + i;
                    final byte[] digest = digests.get(i);
                    claimFutures.add(CompletableFuture.supplyAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            return repo.claim(attemptId, digest, sharedUuid.toString(), "PlayerOne",
                                now.plusSeconds(10), expires).get(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, pool));
                }

                int claimedCount = 0;
                for (CompletableFuture<LinkAttemptRepository.ClaimResult> future : claimFutures) {
                    if (future.get(10, TimeUnit.SECONDS) == LinkAttemptRepository.ClaimResult.CLAIMED) {
                        claimedCount++;
                    }
                }
                assertEquals(1, claimedCount);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void hmacDigestsDifferForDifferentCodesAndMatchForIdenticalCodes() throws Exception {
        byte[] secret = HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret();
        HmacDigestService hmac = new HmacDigestService(secret);

        byte[] d1a = hmac.digest("ALPHA-1234");
        byte[] d1b = hmac.digest("ALPHA-1234");
        byte[] d2 = hmac.digest("BRAVO-5678");

        assertArrayEquals(d1a, d1b);
        assertTrue(hmac.isEqual(d1a, d1b));
        assertFalse(hmac.isEqual(d1a, d2));
    }

    @Test
    void secretRotationInvalidatesPendingAttemptsWhilePreservingPermanentLinks() throws Exception {
        Path dbPath = tempDir.resolve("rotation.db");
        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            Instant now = Instant.ofEpochSecond(3_000);
            Instant expires = now.plusSeconds(300);

            Path keyPath = tempDir.resolve("hmac.key");
            HmacDigestService oldHmac = new HmacDigestService(HmacSecretFile.loadOrCreate(keyPath).secret());

            LinkingCodeGenerator codeGenerator = new LinkingCodeGenerator();
            String confirmedCode = codeGenerator.generate();
            assertTrue(repo.createPending("att-confirmed", "discord-perm", oldHmac.digest(confirmedCode), now, expires)
                .get(5, TimeUnit.SECONDS));
            UUID permUuid = UUID.randomUUID();
            assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
                repo.claim("att-confirmed", oldHmac.digest(confirmedCode), permUuid.toString(), "PermPlayer",
                    now.plusSeconds(5), expires).get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
                repo.confirm("att-confirmed", "discord-perm", now.plusSeconds(10))
                    .get(5, TimeUnit.SECONDS));

            String pendingCode = codeGenerator.generate();
            assertTrue(repo.createPending("att-pending", "discord-pend", oldHmac.digest(pendingCode), now, expires)
                .get(5, TimeUnit.SECONDS));

            // Rotate secret by deleting and recreating key file.
            Files.delete(keyPath);
            HmacDigestService newHmac = new HmacDigestService(HmacSecretFile.loadOrCreate(keyPath).secret());

            assertEquals(LinkAttemptRepository.ClaimResult.NOT_FOUND,
                repo.claim("att-pending", newHmac.digest(pendingCode), UUID.randomUUID().toString(),
                    "PendPlayer", now.plusSeconds(15), expires).get(5, TimeUnit.SECONDS));

            assertEquals(LinkAttemptRepository.ConfirmationResult.ALREADY_LINKED,
                repo.confirm("att-confirmed", "discord-perm", now.plusSeconds(20))
                    .get(5, TimeUnit.SECONDS));

            Integer permCount = db.inWriteTransaction(connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                    "SELECT COUNT(*) FROM permanent_links WHERE discord_snowflake = 'discord-perm'");
                     ResultSet rs = query.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(1, permCount);
        }
    }

    @Test
    void rawLinkingCodesNeverAppearInSqliteDatabaseFile() throws Exception {
        Path dbPath = tempDir.resolve("no-raw-codes.db");
        String rawCode;
        DatabaseManager db = new DatabaseManager(dbPath);
        try {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Clock clock = Clock.systemUTC();
            LinkingService service = new LinkingService(
                repo,
                hmac,
                new LinkingCodeGenerator(),
                clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock));

            LinkingService.StartLinkResult started =
                service.startLinking("100000000000000123").get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());
            rawCode = started.rawCode();
            // Only the HMAC digest is persisted for the attempt.
            byte[] storedDigest = db.inWriteTransaction(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT code_digest FROM link_attempt WHERE initiator_discord_id = ?")) {
                    ps.setString(1, "100000000000000123");
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getBytes(1) : null;
                    }
                }
            }).get(5, TimeUnit.SECONDS);
            assertTrue(storedDigest != null
                && java.security.MessageDigest.isEqual(storedDigest, hmac.digest(rawCode)));
        } finally {
            db.close();
        }
        assertNull(db.cleanupFailure());

        byte[] dbBytes = Files.readAllBytes(dbPath);
        assertFalse(new String(dbBytes, StandardCharsets.ISO_8859_1).contains(rawCode));

        Path walPath = Path.of(dbPath + "-wal");
        if (Files.exists(walPath)) {
            byte[] walBytes = Files.readAllBytes(walPath);
            assertFalse(new String(walBytes, StandardCharsets.ISO_8859_1).contains(rawCode));
        }
    }
}
