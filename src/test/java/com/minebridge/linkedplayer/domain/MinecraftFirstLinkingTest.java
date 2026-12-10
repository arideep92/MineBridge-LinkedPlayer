package com.minebridge.linkedplayer.domain;

import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.AuditLogRepository;
import com.minebridge.linkedplayer.storage.DatabaseAuditLogger;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Minecraft-first linking domain tests. Brute-force note: six-digit codes
 * are protected by the per-user entry limiter, per-code failure budget,
 * and 5-minute expiry exercised here.
 */
class MinecraftFirstLinkingTest {
    private static final String DISCORD_1 = "100000000000000001";
    private static final String DISCORD_2 = "100000000000000002";

    @TempDir
    Path tempDir;

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    private LinkingService newService(DatabaseManager db, Clock clock,
                                      LinkingCodeGenerator generator,
                                      AuditLogger auditLogger,
                                      int codeEntryPerMinute,
                                      int maxFailedPerCode) throws Exception {
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-" + UUID.randomUUID() + ".key")).secret());
        return new LinkingService(
            new LinkAttemptRepository(db), hmac, generator, clock,
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            Duration.ofMinutes(5), Duration.ofMinutes(5),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(codeEntryPerMinute, Duration.ofMinutes(1), clock),
            5, maxFailedPerCode, auditLogger);
    }

    @Test
    void minecraftFirstFullFlowWithAttemptBoundConfirmation() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(100_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-first.db"))) {
            db.initialize();
            AuditLogRepository auditRepo = new AuditLogRepository(db);
            LinkingService service = newService(db, clock, new LinkingCodeGenerator(),
                new DatabaseAuditLogger(auditRepo, Logger.getLogger("test")), 10, 3);
            UUID mcUuid = UUID.randomUUID();

            var started = service.startLinkingFromMinecraft(mcUuid, "Steve").get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());
            assertTrue(started.rawCode().matches("[0-9]{6}"));

            // Duplicate active attempt for same Minecraft account conflicts.
            assertEquals(LinkingService.StartLinkStatus.CONFLICT,
                service.startLinkingFromMinecraft(mcUuid, "Steve").get(5, TimeUnit.SECONDS).status());

            // Wrong code is indistinguishable; no binding happens.
            var wrong = service.enterCodeFromDiscord("999999", DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE, wrong.result());

            // Correct code binds attempt to DISCORD_1.
            var entered = service.enterCodeFromDiscord(started.rawCode(), DISCORD_1)
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.ENTERED, entered.result());
            assertEquals(mcUuid, entered.minecraftUuid());
            assertEquals("Steve", entered.playerName());

            // Code cannot be entered again (single-use binding).
            var replay = service.enterCodeFromDiscord(started.rawCode(), DISCORD_2)
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE, replay.result());

            // Another Discord user cannot confirm this attempt.
            assertEquals(LinkingService.ConfirmResult.NOT_FOUND,
                service.confirmLinkingAttempt(entered.attemptId(), DISCORD_2).get(5, TimeUnit.SECONDS));

            // Initiator confirms; repeated confirmation is idempotent.
            assertEquals(LinkingService.ConfirmResult.CONFIRMED,
                service.confirmLinkingAttempt(entered.attemptId(), DISCORD_1).get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.ConfirmResult.ALREADY_LINKED,
                service.confirmLinkingAttempt(entered.attemptId(), DISCORD_1).get(5, TimeUnit.SECONDS));

            var linked = service.linkedAccountByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertTrue(linked.isPresent());
            assertEquals("Steve", linked.get().playerName());
            assertEquals(mcUuid, linked.get().minecraftUuid());

            // Audit persisted, and the raw code appears nowhere.
            List<AuditLogRepository.AuditEntry> entries =
                auditRepo.listRecent(50, 0).get(5, TimeUnit.SECONDS);
            assertTrue(entries.stream().anyMatch(e -> e.eventType().equals("LINK_STARTED")));
            assertTrue(entries.stream().anyMatch(e -> e.eventType().equals("CODE_ACCEPTED")));
            assertTrue(entries.stream().anyMatch(e -> e.eventType().equals("LINK_CONFIRMED")));
            assertTrue(entries.stream().noneMatch(e ->
                started.rawCode().equals(e.detail()) || started.rawCode().equals(e.auditId())));
        }
    }

    @Test
    void codeCollisionIsRetriedWithFreshCode() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(200_000));
        Deque<Integer> values = new ArrayDeque<>(List.of(123456, 123456, 654321));
        SecureRandom stub = new SecureRandom() {
            @Override
            public int nextInt(int bound) {
                assertEquals(1_000_000, bound);
                return values.removeFirst();
            }
        };
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("collision.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock,
                new LinkingCodeGenerator(stub), AuditLogger.NOOP, 10, 3);
            var first = service.startLinkingFromMinecraft(UUID.randomUUID(), "One")
                .get(5, TimeUnit.SECONDS);
            assertEquals("123456", first.rawCode());
            var second = service.startLinkingFromMinecraft(UUID.randomUUID(), "Two")
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, second.status());
            assertEquals("654321", second.rawCode());
        }
    }

    @Test
    void expiredCodeCannotBeEntered() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(300_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-expiry.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, new LinkingCodeGenerator(),
                AuditLogger.NOOP, 10, 3);
            var started = service.startLinkingFromMinecraft(UUID.randomUUID(), "Late")
                .get(5, TimeUnit.SECONDS);
            clock.advance(Duration.ofMinutes(6));
            var entered = service.enterCodeFromDiscord(started.rawCode(), DISCORD_1)
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE, entered.result());
        }
    }

    @Test
    void perUserCodeEntryRateLimitBlocksGuessing() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(400_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-brute.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, new LinkingCodeGenerator(),
                AuditLogger.NOOP, 3, 3);
            for (int i = 0; i < 3; i++) {
                assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE,
                    service.enterCodeFromDiscord("111111", DISCORD_1).get(5, TimeUnit.SECONDS).result());
            }
            assertEquals(LinkingService.EnterCodeResult.RATE_LIMITED,
                service.enterCodeFromDiscord("222222", DISCORD_1).get(5, TimeUnit.SECONDS).result());
        }
    }

    @Test
    void perCodeFailureBudgetCancelsCodeAfterConflictingEntries() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(500_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-percode.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, new LinkingCodeGenerator(),
                AuditLogger.NOOP, 100, 3);
            // DISCORD_1 already has an active (legacy Discord-first) attempt,
            // so entering the Minecraft code conflicts and burns the budget.
            assertEquals(LinkingService.StartLinkStatus.CREATED,
                service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS).status());
            var started = service.startLinkingFromMinecraft(UUID.randomUUID(), "Victim")
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.CONFLICT,
                service.enterCodeFromDiscord(started.rawCode(), DISCORD_1).get(5, TimeUnit.SECONDS).result());
            assertEquals(LinkingService.EnterCodeResult.CONFLICT,
                service.enterCodeFromDiscord(started.rawCode(), DISCORD_1).get(5, TimeUnit.SECONDS).result());
            assertEquals(LinkingService.EnterCodeResult.TOO_MANY_FAILURES,
                service.enterCodeFromDiscord(started.rawCode(), DISCORD_1).get(5, TimeUnit.SECONDS).result());
            // Cancelled code is dead even for a clean Discord user.
            assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE,
                service.enterCodeFromDiscord(started.rawCode(), DISCORD_2).get(5, TimeUnit.SECONDS).result());
            assertNotEquals(LinkingService.LinkState.LINKED,
                service.statusByDiscord(DISCORD_2).get(5, TimeUnit.SECONDS).state());
        }
    }

    @Test
    void cancelAttemptOnlyForInitiator() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(600_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-cancel.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, new LinkingCodeGenerator(),
                AuditLogger.NOOP, 10, 3);
            var started = service.startLinkingFromMinecraft(UUID.randomUUID(), "Steve")
                .get(5, TimeUnit.SECONDS);
            var entered = service.enterCodeFromDiscord(started.rawCode(), DISCORD_1)
                .get(5, TimeUnit.SECONDS);
            assertEquals(false, service.cancelLinkingAttempt(entered.attemptId(), DISCORD_2)
                .get(5, TimeUnit.SECONDS));
            assertEquals(true, service.cancelLinkingAttempt(entered.attemptId(), DISCORD_1)
                .get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.ConfirmResult.NOT_FOUND,
                service.confirmLinkingAttempt(entered.attemptId(), DISCORD_1).get(5, TimeUnit.SECONDS));
        }
    }
}
