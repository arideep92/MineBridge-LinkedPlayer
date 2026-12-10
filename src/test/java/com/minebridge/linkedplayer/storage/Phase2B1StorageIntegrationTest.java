package com.minebridge.linkedplayer.storage;

import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Phase2B1StorageIntegrationTest {
    @TempDir
    Path tempDir;

    @Test
    void claimByDigestHandlesSuccessUnknownAndExpired() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("claim-digest.db"))) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Instant now = Instant.ofEpochSecond(5_000);
            Instant expires = now.plusSeconds(300);

            byte[] validDigest = hmac.digest("VALIDCODE123");
            assertTrue(repo.createPending("att-1", "discord-1", validDigest, now, expires)
                .get(5, TimeUnit.SECONDS));

            assertEquals(LinkAttemptRepository.ClaimResult.NOT_FOUND,
                repo.claimByDigest(hmac.digest("UNKNOWNCODE1"), UUID.randomUUID().toString(),
                    "Ghost", now.plusSeconds(5), expires).get(5, TimeUnit.SECONDS));

            assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
                repo.claimByDigest(validDigest, UUID.randomUUID().toString(),
                    "Steve", now.plusSeconds(10), expires).get(5, TimeUnit.SECONDS));

            byte[] expiredDigest = hmac.digest("EXPIREDCODE1");
            assertTrue(repo.createPending("att-2", "discord-2", expiredDigest, now, now.plusSeconds(10))
                .get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ClaimResult.EXPIRED,
                repo.claimByDigest(expiredDigest, UUID.randomUUID().toString(),
                    "Alex", now.plusSeconds(20), now.plusSeconds(320)).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentClaimsForSameCodeAllowExactlyOneClaim() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("concurrent-same-code.db"))) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Instant now = Instant.ofEpochSecond(6_000);
            Instant expires = now.plusSeconds(300);

            byte[] digest = hmac.digest("SHAREDCODE12");
            assertTrue(repo.createPending("att-shared", "discord-shared", digest, now, expires)
                .get(5, TimeUnit.SECONDS));

            int threads = 4;
            CyclicBarrier barrier = new CyclicBarrier(threads);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<CompletableFuture<LinkAttemptRepository.ClaimResult>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    final String uuid = UUID.randomUUID().toString();
                    futures.add(CompletableFuture.supplyAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            return repo.claimByDigest(digest, uuid, "Player", now.plusSeconds(5), expires)
                                .get(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, pool));
                }

                int claimed = 0;
                for (CompletableFuture<LinkAttemptRepository.ClaimResult> f : futures) {
                    if (f.get(10, TimeUnit.SECONDS) == LinkAttemptRepository.ClaimResult.CLAIMED) {
                        claimed++;
                    }
                }
                assertEquals(1, claimed);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void atomicUnlinkInsertsAuditAndCancelsActiveAttempts() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("unlink-atomic.db"))) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Instant now = Instant.ofEpochSecond(7_000);
            Instant expires = now.plusSeconds(300);
            String mcUuid = UUID.randomUUID().toString();

            assertTrue(repo.createPending("att-link", "discord-u", hmac.digest("LINKCODE1234"), now, expires)
                .get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
                repo.claimByDigest(hmac.digest("LINKCODE1234"), mcUuid, "UnlinkPlayer", now.plusSeconds(5), expires)
                    .get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
                repo.confirm("att-link", "discord-u", now.plusSeconds(10)).get(5, TimeUnit.SECONDS));

            assertEquals(LinkAttemptRepository.UnlinkResult.UNLINKED,
                repo.unlinkByDiscord("discord-u", "DISCORD_SELF", "discord-u", "self-unlink", now.plusSeconds(20))
                    .get(5, TimeUnit.SECONDS));
            assertTrue(repo.findLinkByDiscord("discord-u").get(5, TimeUnit.SECONDS).isEmpty());

            Integer auditCount = db.inWriteTransaction(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT COUNT(*) FROM unlink_audit WHERE discord_snowflake = 'discord-u' AND minecraft_uuid = ?")) {
                    ps.setString(1, mcUuid);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getInt(1);
                    }
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(1, auditCount);
        }
    }

    @Test
    void unlinkRollsBackIfAuditInsertionFails() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("unlink-rollback.db"))) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Instant now = Instant.ofEpochSecond(8_000);
            Instant expires = now.plusSeconds(300);
            String mcUuid = UUID.randomUUID().toString();

            assertTrue(repo.createPending("att-rb", "discord-rb", hmac.digest("RBCODE123456"), now, expires)
                .get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
                repo.claimByDigest(hmac.digest("RBCODE123456"), mcUuid, "RbPlayer", now.plusSeconds(5), expires)
                    .get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
                repo.confirm("att-rb", "discord-rb", now.plusSeconds(10)).get(5, TimeUnit.SECONDS));

            db.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement()) {
                    st.execute("""
                        CREATE TRIGGER fail_unlink_audit
                        BEFORE INSERT ON unlink_audit
                        BEGIN
                            SELECT RAISE(ABORT, 'injected audit failure');
                        END
                        """);
                }
                return null;
            }).get(5, TimeUnit.SECONDS);

            assertThrows(ExecutionException.class, () ->
                repo.unlinkByDiscord("discord-rb", "DISCORD_SELF", "discord-rb", "self-unlink", now.plusSeconds(20))
                    .get(5, TimeUnit.SECONDS));

            // Permanent link must still exist due to rollback.
            assertTrue(repo.findLinkByDiscord("discord-rb").get(5, TimeUnit.SECONDS).isPresent());
        }
    }

    @Test
    void phase2aDatabaseMigratesSafelyAndPreservesPermanentLinks() throws Exception {
        Path dbPath = tempDir.resolve("phase2a-legacy.db");
        String linkedUuid = UUID.randomUUID().toString();
        String awaitingUuid = UUID.randomUUID().toString();
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-legacy.key")).secret());
        createFaithfulPhase2aFixture(dbPath, linkedUuid, awaitingUuid, hmac);

        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);

            var link = repo.findLinkByDiscord("legacy-linked").get(5, TimeUnit.SECONDS);
            assertTrue(link.isPresent());
            assertEquals(linkedUuid, link.get().minecraftUuid());

            var pending = repo.findActiveAttemptByDiscord("legacy-pending", Instant.ofEpochSecond(1_000))
                .get(5, TimeUnit.SECONDS);
            assertTrue(pending.isPresent());
            assertEquals("PENDING_CODE", pending.get().state());

            var awaiting = repo.findActiveAttemptByDiscord("legacy-awaiting", Instant.ofEpochSecond(1_000))
                .get(5, TimeUnit.SECONDS);
            assertTrue(awaiting.isPresent());
            assertEquals("AWAITING_DISCORD_CONFIRMATION", awaiting.get().state());

            Integer indexCount = db.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name IN "
                             + "('one_active_attempt_per_discord','one_active_attempt_per_minecraft',"
                             + "'pending_code_expiry','confirmation_expiry')")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(4, indexCount);

            Integer version = db.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(3, version);
        }
    }

    @Test
    void migrationFailureRollsBackAndRetrySucceeds() throws Exception {
        Path dbPath = tempDir.resolve("migration-retry.db");
        String linkedUuid = UUID.randomUUID().toString();
        String awaitingUuid = UUID.randomUUID().toString();
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-retry.key")).secret());
        createFaithfulPhase2aFixture(dbPath, linkedUuid, awaitingUuid, hmac);

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.execute("CREATE VIEW unlink_audit AS SELECT 1 AS blocker");
        }

        try (DatabaseManager failingDb = new DatabaseManager(dbPath)) {
            assertThrows(Exception.class, failingDb::initialize);
        }

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            st.execute("DROP VIEW unlink_audit");
        }

        try (DatabaseManager retryDb = new DatabaseManager(dbPath)) {
            retryDb.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(retryDb);
            assertTrue(repo.findLinkByDiscord("legacy-linked").get(5, TimeUnit.SECONDS).isPresent());
            Integer version = retryDb.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(3, version);
        }
    }

    @Test
    void unsupportedFutureSchemaVersionIsRejected() throws Exception {
        Path dbPath = tempDir.resolve("future-version.db");
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.executeUpdate("CREATE TABLE known_data (k TEXT PRIMARY KEY, v TEXT)");
            st.executeUpdate("CREATE INDEX known_idx ON known_data(v)");
            st.executeUpdate("INSERT INTO known_data VALUES ('keep', 'me')");
            st.execute("PRAGMA user_version = 99");
        }
        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            assertThrows(Exception.class, db::initialize);
        }
        // Rejection must be non-destructive: version, schema objects, and rows unchanged.
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                assertTrue(rs.next());
                assertEquals(99, rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery(
                "SELECT type, name FROM sqlite_master ORDER BY type, name")) {
                java.util.List<String> objects = new java.util.ArrayList<>();
                while (rs.next()) {
                    objects.add(rs.getString(1) + ":" + rs.getString(2));
                }
                assertEquals(
                    java.util.List.of("index:known_idx", "index:sqlite_autoindex_known_data_1",
                        "table:known_data"),
                    objects);
            }
            try (ResultSet rs = st.executeQuery("SELECT v FROM known_data WHERE k = 'keep'")) {
                assertTrue(rs.next());
                assertEquals("me", rs.getString(1));
            }
        }
    }

    @Test
    void nonUniqueConstraintFailurePropagatesFromCreatePending() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("not-null-prop.db"))) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-nn.key")).secret());
            Instant now = Instant.ofEpochSecond(9_000);

            // Schema v3 allows a NULL initiator (Minecraft-initiated attempts), so
            // exercise NOT NULL propagation via permanent_links.minecraft_uuid.
            assertTrue(repo.createPending("att-null-initiator", null, hmac.digest("000001"),
                now, now.plusSeconds(300)).get(5, TimeUnit.SECONDS));
            ExecutionException ex = assertThrows(ExecutionException.class, () ->
                db.inWriteTransaction(connection -> {
                    try (PreparedStatement ps = connection.prepareStatement(
                        "INSERT INTO permanent_links (discord_snowflake, minecraft_uuid, linked_at) VALUES (?, NULL, ?)")) {
                        ps.setString(1, "100000000000000001");
                        ps.setLong(2, now.getEpochSecond());
                        ps.executeUpdate();
                    }
                    return null;
                }).get(5, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof java.sql.SQLException);
        }
    }

    @Test
    void confirmationRacingWithUnlinkLeavesConsistentDatabaseState() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("confirm-vs-unlink.db"))) {
            db.initialize();
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-race.key")).secret());
            Instant now = Instant.ofEpochSecond(10_000);
            Instant expires = now.plusSeconds(300);
            String discordId = "100000000000000099";
            String mcUuid = UUID.randomUUID().toString();

            assertTrue(repo.createPending("att-race", discordId, hmac.digest("RACECODE1234"), now, expires)
                .get(5, TimeUnit.SECONDS));
            assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
                repo.claimByDigest(hmac.digest("RACECODE1234"), mcUuid, "RacePlayer",
                    now.plusSeconds(5), expires).get(5, TimeUnit.SECONDS));

            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CompletableFuture<LinkAttemptRepository.ConfirmationResult> confirmFuture =
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            return repo.confirmByDiscord(discordId, () -> now.plusSeconds(10))
                                .get(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, pool);

                CompletableFuture<LinkAttemptRepository.UnlinkResult> unlinkFuture =
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            return repo.unlinkByDiscord(discordId, "DISCORD_SELF", discordId,
                                "self-unlink", now.plusSeconds(10)).get(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, pool);

                LinkAttemptRepository.ConfirmationResult confirmResult = confirmFuture.get(10, TimeUnit.SECONDS);
                LinkAttemptRepository.UnlinkResult unlinkResult = unlinkFuture.get(10, TimeUnit.SECONDS);

                boolean linkedInDb = repo.findLinkByDiscord(discordId).get(5, TimeUnit.SECONDS).isPresent();
                boolean activeInDb = repo.findActiveAttemptByDiscord(discordId, now.plusSeconds(15))
                    .get(5, TimeUnit.SECONDS).isPresent();
                assertFalse(activeInDb);
                if (confirmResult == LinkAttemptRepository.ConfirmationResult.CONFIRMED
                    && unlinkResult == LinkAttemptRepository.UnlinkResult.CANCELLED_ACTIVE_ONLY) {
                    assertTrue(linkedInDb);
                } else if (confirmResult == LinkAttemptRepository.ConfirmationResult.CONFIRMED
                    && unlinkResult == LinkAttemptRepository.UnlinkResult.UNLINKED) {
                    assertFalse(linkedInDb);
                } else {
                    assertEquals(LinkAttemptRepository.ConfirmationResult.NOT_FOUND, confirmResult);
                    assertEquals(LinkAttemptRepository.UnlinkResult.CANCELLED_ACTIVE_ONLY, unlinkResult);
                    assertFalse(linkedInDb);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static void createFaithfulPhase2aFixture(
        Path dbPath,
        String linkedUuid,
        String awaitingUuid,
        HmacDigestService hmac) throws Exception {
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.executeUpdate("""
                CREATE TABLE permanent_links (
                    discord_snowflake TEXT PRIMARY KEY,
                    minecraft_uuid TEXT NOT NULL UNIQUE,
                    linked_at INTEGER NOT NULL
                )
                """);
            st.executeUpdate("""
                CREATE TABLE link_attempt (
                    attempt_id TEXT PRIMARY KEY,
                    initiator_discord_id TEXT NOT NULL,
                    minecraft_uuid TEXT,
                    player_name TEXT,
                    code_digest BLOB NOT NULL UNIQUE CHECK (length(code_digest) = 32),
                    state TEXT NOT NULL CHECK (
                        state IN (
                            'PENDING_CODE',
                            'AWAITING_DISCORD_CONFIRMATION',
                            'LINKED',
                            'CANCELLED',
                            'EXPIRED'
                        )
                    ),
                    created_at INTEGER NOT NULL,
                    code_expires_at INTEGER,
                    claim_time INTEGER,
                    confirmation_expires_at INTEGER
                )
                """);
            st.executeUpdate("""
                CREATE UNIQUE INDEX one_active_attempt_per_discord
                ON link_attempt(initiator_discord_id)
                WHERE state IN ('PENDING_CODE', 'AWAITING_DISCORD_CONFIRMATION')
                """);
            st.executeUpdate("""
                CREATE UNIQUE INDEX one_active_claim_per_minecraft_uuid
                ON link_attempt(minecraft_uuid)
                WHERE state = 'AWAITING_DISCORD_CONFIRMATION'
                  AND minecraft_uuid IS NOT NULL
                """);
            st.executeUpdate("""
                CREATE INDEX pending_code_expiry
                ON link_attempt(code_expires_at)
                WHERE state = 'PENDING_CODE'
                """);
            st.executeUpdate("""
                CREATE INDEX confirmation_expiry
                ON link_attempt(confirmation_expires_at)
                WHERE state = 'AWAITING_DISCORD_CONFIRMATION'
                """);
            st.executeUpdate("""
                CREATE TABLE confirmation_audit (
                    attempt_id TEXT PRIMARY KEY,
                    discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL,
                    confirmed_at INTEGER NOT NULL
                )
                """);
            st.executeUpdate("INSERT INTO permanent_links VALUES ('legacy-linked', '" + linkedUuid + "', 500)");
            try (PreparedStatement ps = raw.prepareStatement(
                "INSERT INTO link_attempt VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, "att-pending");
                ps.setString(2, "legacy-pending");
                ps.setNull(3, java.sql.Types.VARCHAR);
                ps.setNull(4, java.sql.Types.VARCHAR);
                ps.setBytes(5, hmac.digest("LEGACY111111"));
                ps.setString(6, "PENDING_CODE");
                ps.setLong(7, 900);
                ps.setLong(8, 1_500);
                ps.setNull(9, java.sql.Types.INTEGER);
                ps.setNull(10, java.sql.Types.INTEGER);
                ps.executeUpdate();

                ps.setString(1, "att-awaiting");
                ps.setString(2, "legacy-awaiting");
                ps.setString(3, awaitingUuid);
                ps.setString(4, "AwaitingPlayer");
                ps.setBytes(5, hmac.digest("LEGACY222222"));
                ps.setString(6, "AWAITING_DISCORD_CONFIRMATION");
                ps.setLong(7, 900);
                ps.setLong(8, 1_500);
                ps.setLong(9, 950);
                ps.setLong(10, 1_500);
                ps.executeUpdate();

                ps.setString(1, "att-linked");
                ps.setString(2, "legacy-linked");
                ps.setString(3, linkedUuid);
                ps.setString(4, "LinkedPlayer");
                ps.setBytes(5, hmac.digest("LEGACY333333"));
                ps.setString(6, "LINKED");
                ps.setLong(7, 400);
                ps.setLong(8, 700);
                ps.setLong(9, 450);
                ps.setLong(10, 750);
                ps.executeUpdate();
            }
        }
    }

    @Test
    void version2DatabaseMissingUnlinkAuditIsRepairedSafely() throws Exception {
        Path dbPath = tempDir.resolve("v2-missing-audit.db");
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.executeUpdate("""
                CREATE TABLE permanent_links (
                    discord_snowflake TEXT PRIMARY KEY,
                    minecraft_uuid TEXT NOT NULL UNIQUE,
                    linked_at INTEGER NOT NULL
                )
                """);
            st.executeUpdate("""
                CREATE TABLE link_attempt (
                    attempt_id TEXT PRIMARY KEY,
                    initiator_discord_id TEXT NOT NULL,
                    minecraft_uuid TEXT,
                    player_name TEXT,
                    code_digest BLOB NOT NULL UNIQUE CHECK (length(code_digest) = 32),
                    state TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    code_expires_at INTEGER,
                    claim_time INTEGER,
                    confirmation_expires_at INTEGER
                )
                """);
            st.executeUpdate("""
                CREATE TABLE confirmation_audit (
                    attempt_id TEXT PRIMARY KEY,
                    discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL,
                    confirmed_at INTEGER NOT NULL
                )
                """);
            st.execute("PRAGMA user_version = 2");
        }

        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            Integer tableCount = db.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'unlink_audit'")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(1, tableCount);
        }
    }

    // --- Final remediation: permanent unlink with a separate active attempt ---

    private void seedPermanentPlusSeparateActiveAttempt(
        DatabaseManager db, HmacDigestService hmac, Instant now, String mcUuid) throws Exception {
        LinkAttemptRepository repo = new LinkAttemptRepository(db);
        // Permanent mapping: Discord A <-> Minecraft UUID A (real flow).
        assertTrue(repo.createPending("att-a", "discord-a",
            hmac.digest("ACODE1234567"), now, now.plusSeconds(300)).get(5, TimeUnit.SECONDS));
        assertEquals(LinkAttemptRepository.ClaimResult.CLAIMED,
            repo.claimByDigest(hmac.digest("ACODE1234567"), mcUuid, "PlayerA",
                now.plusSeconds(5), now.plusSeconds(300)).get(5, TimeUnit.SECONDS));
        assertEquals(LinkAttemptRepository.ConfirmationResult.CONFIRMED,
            repo.confirm("att-a", "discord-a", now.plusSeconds(10)).get(5, TimeUnit.SECONDS));
        // Separate active attempt: Discord B awaiting confirmation on the same
        // Minecraft UUID. Seeded directly because the claim path (correctly)
        // refuses a second claim on an already-linked UUID.
        db.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO link_attempt (
                    attempt_id, initiator_discord_id, minecraft_uuid, player_name,
                    code_digest, state, created_at, code_expires_at,
                    claim_time, confirmation_expires_at
                ) VALUES ('att-b', 'discord-b', ?, 'PlayerA', ?, 'AWAITING_DISCORD_CONFIRMATION',
                          ?, ?, ?, ?)
                """)) {
                ps.setString(1, mcUuid);
                ps.setBytes(2, hmac.digest("BCODE1234567"));
                ps.setLong(3, now.getEpochSecond());
                ps.setLong(4, now.plusSeconds(300).getEpochSecond());
                ps.setLong(5, now.plusSeconds(5).getEpochSecond());
                ps.setLong(6, now.plusSeconds(300).getEpochSecond());
                ps.executeUpdate();
            }
            return null;
        }).get(5, TimeUnit.SECONDS);
        // Unrelated pending attempt belonging to Discord C: must stay untouched.
        assertTrue(repo.createPending("att-c", "discord-c",
            hmac.digest("CCODE1234567"), now, now.plusSeconds(300)).get(5, TimeUnit.SECONDS));
    }

    private String attemptState(DatabaseManager db, String attemptId) throws Exception {
        return db.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                "SELECT state FROM link_attempt WHERE attempt_id = ?")) {
                ps.setString(1, attemptId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }).get(5, TimeUnit.SECONDS);
    }

    private void assertUnlinkWithSeparateActiveInvariants(
        DatabaseManager db, String mcUuid, String expectedActorType, Instant now) throws Exception {
        LinkAttemptRepository repo = new LinkAttemptRepository(db);
        assertTrue(repo.findLinkByDiscord("discord-a").get(5, TimeUnit.SECONDS).isEmpty());
        assertTrue(repo.findLinkByUuid(mcUuid).get(5, TimeUnit.SECONDS).isEmpty());
        assertEquals("CANCELLED", attemptState(db, "att-b"));
        assertEquals("PENDING_CODE", attemptState(db, "att-c"));
        // Cancelled attempt is no longer confirmable by its owner.
        assertEquals(LinkAttemptRepository.ConfirmationResult.NOT_FOUND,
            repo.confirmByDiscord("discord-b", () -> now.plusSeconds(30)).get(5, TimeUnit.SECONDS));
        // Exactly one audit row, identifying the deleted permanent mapping.
        Integer auditCount = db.inWriteTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("""
                SELECT COUNT(*) FROM unlink_audit
                WHERE discord_snowflake = 'discord-a' AND minecraft_uuid = ?
                  AND actor_type = ? AND actor_id IS NOT NULL
                """)) {
                ps.setString(1, mcUuid);
                ps.setString(2, expectedActorType);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        }).get(5, TimeUnit.SECONDS);
        assertEquals(1, auditCount);
    }

    @Test
    void permanentUnlinkByDiscordCancelsSeparateActiveAttempt() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("perm-unlink-discord.db"))) {
            db.initialize();
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-pud.key")).secret());
            Instant now = Instant.ofEpochSecond(20_000);
            String mcUuid = UUID.randomUUID().toString();
            seedPermanentPlusSeparateActiveAttempt(db, hmac, now, mcUuid);

            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            assertEquals(LinkAttemptRepository.UnlinkResult.UNLINKED,
                repo.unlinkByDiscord("discord-a", "DISCORD_SELF", "discord-a", "self-unlink",
                    now.plusSeconds(20)).get(5, TimeUnit.SECONDS));
            assertUnlinkWithSeparateActiveInvariants(db, mcUuid, "DISCORD_SELF", now);
            // Repeated unlink is safe and does not create another audit row.
            assertEquals(LinkAttemptRepository.UnlinkResult.NOT_LINKED,
                repo.unlinkByDiscord("discord-a", "DISCORD_SELF", "discord-a", "self-unlink",
                    now.plusSeconds(25)).get(5, TimeUnit.SECONDS));
            assertEquals("CANCELLED", attemptState(db, "att-b"));
        }
    }

    @Test
    void permanentUnlinkByMinecraftCancelsSeparateActiveAttempt() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("perm-unlink-mc.db"))) {
            db.initialize();
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-pum.key")).secret());
            Instant now = Instant.ofEpochSecond(21_000);
            String mcUuid = UUID.randomUUID().toString();
            seedPermanentPlusSeparateActiveAttempt(db, hmac, now, mcUuid);

            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            assertEquals(LinkAttemptRepository.UnlinkResult.UNLINKED,
                repo.unlinkByUuid(mcUuid, "MINECRAFT_SELF", mcUuid, "self-unlink",
                    now.plusSeconds(20)).get(5, TimeUnit.SECONDS));
            assertUnlinkWithSeparateActiveInvariants(db, mcUuid, "MINECRAFT_SELF", now);
            assertEquals(LinkAttemptRepository.UnlinkResult.NOT_LINKED,
                repo.unlinkByUuid(mcUuid, "MINECRAFT_SELF", mcUuid, "self-unlink",
                    now.plusSeconds(25)).get(5, TimeUnit.SECONDS));
            assertEquals("CANCELLED", attemptState(db, "att-b"));
        }
    }

    // --- Final remediation: early-step migration rollback ---

    @Test
    void migrationFailureOnFreshDatabaseRollsBackEarlierDdlAndRetrySucceeds() throws Exception {
        Path dbPath = tempDir.resolve("fresh-migration-rollback.db");
        // Sentinel committed outside the migration must survive untouched, while
        // the VIEW obstruction makes the last migration DDL step fail after the
        // v1 tables/indexes were created inside the migration transaction.
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.executeUpdate("CREATE TABLE sentinel (k TEXT PRIMARY KEY, v TEXT)");
            st.executeUpdate("INSERT INTO sentinel VALUES ('keep', 'me')");
            st.execute("CREATE VIEW unlink_audit AS SELECT 1 AS blocker");
        }

        try (DatabaseManager failingDb = new DatabaseManager(dbPath)) {
            assertThrows(Exception.class, failingDb::initialize);
        }

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")) {
                java.util.List<String> tables = new java.util.ArrayList<>();
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
                assertEquals(java.util.List.of("sentinel"), tables);
            }
            try (ResultSet rs = st.executeQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name IN "
                    + "('one_active_attempt_per_discord','one_active_attempt_per_minecraft',"
                    + "'pending_code_expiry','confirmation_expiry')")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery("SELECT v FROM sentinel WHERE k = 'keep'")) {
                assertTrue(rs.next());
                assertEquals("me", rs.getString(1));
            }
            st.execute("DROP VIEW unlink_audit");
        }

        try (DatabaseManager retryDb = new DatabaseManager(dbPath)) {
            retryDb.initialize();
            Integer version = retryDb.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(3, version);
            Integer schemaCount = retryDb.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM sqlite_master WHERE name IN "
                             + "('permanent_links','link_attempt','confirmation_audit','unlink_audit','audit_log','synced_bans',"
                             + "'one_active_attempt_per_discord','one_active_attempt_per_minecraft',"
                             + "'pending_code_expiry','confirmation_expiry')")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(10, schemaCount);
        }
    }

    // --- Final remediation: missing-index repair on version >= 1 ---

    @Test
    void missingIndexesOnVersion2DatabaseAreRecreatedNonDestructively() throws Exception {
        Path dbPath = tempDir.resolve("v2-missing-indexes.db");
        String linkedUuid = UUID.randomUUID().toString();
        String awaitingUuid = UUID.randomUUID().toString();
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-idx.key")).secret());
        createFaithfulPhase2aFixture(dbPath, linkedUuid, awaitingUuid, hmac);
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = raw.createStatement()) {
            st.executeUpdate("""
                CREATE TABLE unlink_audit (
                    audit_id TEXT PRIMARY KEY, discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL, actor_type TEXT NOT NULL,
                    actor_id TEXT, unlinked_at INTEGER NOT NULL, reason TEXT)
                """);
            st.execute("PRAGMA user_version = 2");
            st.executeUpdate("DROP INDEX one_active_attempt_per_discord");
            st.executeUpdate("DROP INDEX pending_code_expiry");
        }

        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            Integer indexCount = db.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name IN "
                             + "('one_active_attempt_per_discord','one_active_attempt_per_minecraft',"
                             + "'pending_code_expiry','confirmation_expiry')")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(4, indexCount);
            // Existing data untouched by the repair.
            assertTrue(new LinkAttemptRepository(db).findLinkByDiscord("legacy-linked")
                .get(5, TimeUnit.SECONDS).isPresent());
        }
    }
}
