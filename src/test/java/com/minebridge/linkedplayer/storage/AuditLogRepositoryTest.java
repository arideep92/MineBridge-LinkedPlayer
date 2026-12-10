package com.minebridge.linkedplayer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditLogRepositoryTest {
    @TempDir
    Path tempDir;

    @Test
    void appendsListsPaginatesPrunesAndSurvivesReopen() throws Exception {
        Path dbPath = tempDir.resolve("audit.db");
        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            AuditLogRepository repo = new AuditLogRepository(db);
            Instant base = Instant.ofEpochSecond(1_000_000);
            for (int i = 0; i < 15; i++) {
                repo.append("LINK_STARTED", "SUCCESS", "100000000000000001",
                    "11111111-1111-1111-1111-111111111111", "MINECRAFT_SELF", "actor",
                    "detail-" + i, base.plusSeconds(i)).get(5, TimeUnit.SECONDS);
            }
            repo.append("ROLE_SYNC", "UNAVAILABLE", "100000000000000001", null,
                "SYSTEM", "role-sync", "grant:unavailable", base.plusSeconds(100))
                .get(5, TimeUnit.SECONDS);

            List<AuditLogRepository.AuditEntry> page1 =
                repo.listRecent(10, 0).get(5, TimeUnit.SECONDS);
            assertEquals(10, page1.size());
            assertEquals("ROLE_SYNC", page1.get(0).eventType());
            List<AuditLogRepository.AuditEntry> page2 =
                repo.listRecent(10, 10).get(5, TimeUnit.SECONDS);
            assertEquals(6, page2.size());

            var latestRole = repo.findLatestRoleSync("100000000000000001").get(5, TimeUnit.SECONDS);
            assertTrue(latestRole.isPresent());
            assertEquals("UNAVAILABLE", latestRole.get().result());

            int pruned = repo.pruneOlderThan(base.plusSeconds(10)).get(5, TimeUnit.SECONDS);
            assertEquals(10, pruned);
            assertEquals(6L, repo.count().get(5, TimeUnit.SECONDS));
        }

        // Persistence across restart.
        try (DatabaseManager db = new DatabaseManager(dbPath)) {
            db.initialize();
            AuditLogRepository repo = new AuditLogRepository(db);
            assertEquals(6L, repo.count().get(5, TimeUnit.SECONDS));
        }
    }
}
