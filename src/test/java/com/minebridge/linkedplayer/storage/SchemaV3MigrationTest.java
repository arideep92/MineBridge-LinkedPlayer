package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Schema v2 -> v3 migration tests: fresh databases are created directly at
 * v3, existing v2 data is preserved, and a failed migration rolls back so a
 * retry can succeed.
 */
class SchemaV3MigrationTest {
    @TempDir
    Path tempDir;

    private static void createV2Fixture(Path dbPath, UUID linkedUuid) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("""
                CREATE TABLE permanent_links (
                    discord_snowflake TEXT PRIMARY KEY,
                    minecraft_uuid TEXT NOT NULL UNIQUE,
                    linked_at INTEGER NOT NULL
                )""");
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
                )""");
            st.executeUpdate("""
                CREATE TABLE confirmation_audit (
                    attempt_id TEXT PRIMARY KEY,
                    discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL,
                    confirmed_at INTEGER NOT NULL
                )""");
            st.executeUpdate("""
                CREATE TABLE unlink_audit (
                    audit_id TEXT PRIMARY KEY,
                    discord_snowflake TEXT NOT NULL,
                    minecraft_uuid TEXT NOT NULL,
                    actor_type TEXT NOT NULL,
                    actor_id TEXT,
                    unlinked_at INTEGER NOT NULL,
                    reason TEXT
                )""");
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO permanent_links VALUES (?, ?, ?)")) {
                ps.setString(1, "legacy-discord");
                ps.setString(2, linkedUuid.toString());
                ps.setLong(3, 12345L);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO link_attempt (attempt_id, initiator_discord_id, code_digest,
                    state, created_at, code_expires_at)
                VALUES (?, ?, ?, 'PENDING_CODE', ?, ?)""")) {
                ps.setString(1, "legacy-attempt");
                ps.setString(2, "legacy-pending-discord");
                ps.setBytes(3, new byte[32]);
                ps.setLong(4, 100L);
                ps.setLong(5, 9_999_999_999L);
                ps.executeUpdate();
            }
            st.execute("PRAGMA user_version = 2");
        }
    }

    @Test
    void v2DatabaseMigratesToV3PreservingData() throws Exception {
        Path dbPath = tempDir.resolve("v2-to-v3.db");
        UUID linkedUuid = UUID.randomUUID();
        createV2Fixture(dbPath, linkedUuid);

        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            Integer version = db.inWriteTransaction(connection -> {
                try (Statement st = connection.createStatement();
                     ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(3, version);

            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            var link = repo.findLinkByDiscord("legacy-discord").get(5, TimeUnit.SECONDS);
            assertTrue(link.isPresent());
            assertEquals(linkedUuid.toString(), link.get().minecraftUuid());

            // Legacy pending attempt preserved.
            var snapshot = repo.findAttemptSnapshot("legacy-attempt").get(5, TimeUnit.SECONDS);
            assertTrue(snapshot.isPresent());
            assertEquals("PENDING_CODE", snapshot.get().state());

            // v3 tables exist and Minecraft-first creation works (NULL initiator).
            UUID newUuid = UUID.randomUUID();
            byte[] otherDigest = new byte[32];
            java.util.Arrays.fill(otherDigest, (byte) 7);
            assertEquals(LinkAttemptRepository.McCreateResult.CREATED,
                repo.createPendingForMinecraft("v3-attempt", newUuid.toString(), "NewPlayer",
                    otherDigest, Instant.ofEpochSecond(200L), Instant.ofEpochSecond(500L))
                    .get(5, TimeUnit.SECONDS));
            AuditLogRepository audit = new AuditLogRepository(db);
            audit.append("TEST", "SUCCESS", null, null, "TEST", "test", "x",
                Instant.ofEpochSecond(300L)).get(5, TimeUnit.SECONDS);
            assertEquals(1L, audit.count().get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedMigrationRollsBackAndRetrySucceeds() throws Exception {
        Path dbPath = tempDir.resolve("v2-retry.db");
        UUID linkedUuid = UUID.randomUUID();
        createV2Fixture(dbPath, linkedUuid);
        // Blocker: a view named audit_log makes the v3 table creation fail.
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE VIEW audit_log AS SELECT 1 AS blocker");
        }

        try (DatabaseManager failing = new DatabaseManager(dbPath)) {
            try {
                failing.initialize();
                throw new AssertionError("migration should have failed");
            } catch (Exception expected) {
                // rolled back
            }
        }

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                rs.next();
                assertEquals(2, rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery(
                "SELECT COUNT(*) FROM permanent_links WHERE discord_snowflake = 'legacy-discord'")) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }
            st.execute("DROP VIEW audit_log");
        }

        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            assertTrue(new LinkAttemptRepository(db).findLinkByDiscord("legacy-discord")
                .get(5, TimeUnit.SECONDS).isPresent());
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
    void freshDatabaseIsCreatedAtV3() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("fresh.db"))) {
            db.initialize();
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
}
