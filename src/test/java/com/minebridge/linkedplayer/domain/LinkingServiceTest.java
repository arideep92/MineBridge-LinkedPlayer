package com.minebridge.linkedplayer.domain;

import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkingServiceTest {
    private static final String DISCORD_1 = "100000000000000001";
    private static final String DISCORD_2 = "100000000000000002";
    private static final String DISCORD_OTHER = "100000000000000003";

    @TempDir
    Path tempDir;

    @Test
    void codeNormalizerHandlesSixDigitsHyphensAndRejectsInvalid() {
        assertEquals(Optional.of("482193"), CodeNormalizer.normalize(" 482-193 "));
        assertEquals(Optional.of("000042"), CodeNormalizer.normalize("000042"));
        assertEquals(Optional.empty(), CodeNormalizer.normalize(null));
        assertEquals(Optional.empty(), CodeNormalizer.normalize(""));
        assertEquals(Optional.empty(), CodeNormalizer.normalize("48219"));
        assertEquals(Optional.empty(), CodeNormalizer.normalize("4821937"));
        assertEquals(Optional.empty(), CodeNormalizer.normalize("48219A"));
        assertEquals(Optional.empty(), CodeNormalizer.normalize("SHORTS"));
    }

    @Test
    void fullWorkflowStartRedeemConfirmStatusAndUnlink() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(10_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-full.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, 10, 10);

            LinkingService.StartLinkResult started = service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());
            assertNotNull(started.rawCode());
            assertEquals(clock.instant().plus(LinkingService.CODE_TTL), started.expiresAt());

            // H1: Second start for the same Discord account returns CONFLICT without exception.
            assertEquals(LinkingService.StartLinkStatus.CONFLICT,
                service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS).status());

            // Different Discord account can start independently.
            assertEquals(LinkingService.StartLinkStatus.CREATED,
                service.startLinking(DISCORD_2).get(5, TimeUnit.SECONDS).status());

            LinkingService.LinkStatus pendingStatus = service.statusByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.LinkState.PENDING, pendingStatus.state());

            UUID mcUuid = UUID.randomUUID();
            assertEquals(LinkingService.RedeemResult.CLAIMED,
                service.redeemCode(started.rawCode().toLowerCase(), mcUuid, "Steve").get(5, TimeUnit.SECONDS));

            // Duplicate redemption of the same code fails.
            assertEquals(LinkingService.RedeemResult.INVALID_OR_UNAVAILABLE,
                service.redeemCode(started.rawCode(), UUID.randomUUID(), "Alex").get(5, TimeUnit.SECONDS));

            // Wrong Discord actor cannot confirm.
            assertEquals(LinkingService.ConfirmResult.NOT_FOUND,
                service.confirmLinking(DISCORD_OTHER).get(5, TimeUnit.SECONDS));

            // Original Discord actor confirms, and repeated confirmation is idempotent.
            assertEquals(LinkingService.ConfirmResult.CONFIRMED,
                service.confirmLinking(DISCORD_1).get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.ConfirmResult.ALREADY_LINKED,
                service.confirmLinking(DISCORD_1).get(5, TimeUnit.SECONDS));

            LinkingService.LinkStatus byDiscord = service.statusByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.LinkState.LINKED, byDiscord.state());
            assertEquals(mcUuid, byDiscord.minecraftUuid());

            LinkingService.LinkStatus byMc = service.statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.LinkState.LINKED, byMc.state());
            assertEquals(DISCORD_1, byMc.discordUserId());

            assertEquals(LinkingService.UnlinkOutcome.UNLINKED,
                service.unlinkByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.UnlinkOutcome.NOT_LINKED,
                service.unlinkByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS).state());
        }
    }

    @Test
    void expiredCodeAndConflictingMappingsAreRejected() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(20_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-expiry.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, 10, 10);

            LinkingService.StartLinkResult started = service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());

            clock.advance(Duration.ofMinutes(6));
            assertEquals(LinkingService.RedeemResult.EXPIRED,
                service.redeemCode(started.rawCode(), UUID.randomUUID(), "LatePlayer").get(5, TimeUnit.SECONDS));

            // Invalid code format
            assertEquals(LinkingService.RedeemResult.INVALID_CODE,
                service.redeemCode("bad", UUID.randomUUID(), "Player").get(5, TimeUnit.SECONDS));

            // Link DISCORD_1 to uuid-a, then verify conflict for DISCORD_2 and uuid-a
            LinkingService.StartLinkResult aStart = service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS);
            UUID uuidA = UUID.randomUUID();
            assertEquals(LinkingService.RedeemResult.CLAIMED,
                service.redeemCode(aStart.rawCode(), uuidA, "PlayerA").get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.ConfirmResult.CONFIRMED,
                service.confirmLinking(DISCORD_1).get(5, TimeUnit.SECONDS));

            LinkingService.StartLinkResult bStart = service.startLinking(DISCORD_2).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.RedeemResult.CONFLICT,
                service.redeemCode(bStart.rawCode(), uuidA, "PlayerA").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void rateLimitingEnforcesLimitsAndResetsAfterWindow() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(30_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-ratelimit.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, 1, 2);

            assertEquals(LinkingService.StartLinkStatus.CREATED,
                service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS).status());
            assertEquals(LinkingService.StartLinkStatus.RATE_LIMITED,
                service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS).status());

            UUID mcUuid = UUID.randomUUID();
            assertEquals(LinkingService.RedeemResult.INVALID_CODE,
                service.redeemCode("bad", mcUuid, "Player").get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.RedeemResult.INVALID_CODE,
                service.redeemCode("bad", mcUuid, "Player").get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.RedeemResult.RATE_LIMITED,
                service.redeemCode("bad", mcUuid, "Player").get(5, TimeUnit.SECONDS));

            clock.advance(Duration.ofMinutes(2));
            assertTrue(service.redeemCode("bad", mcUuid, "Player").get(5, TimeUnit.SECONDS)
                != LinkingService.RedeemResult.RATE_LIMITED);
        }
    }

    private LinkingService newService(
        DatabaseManager db,
        Clock clock,
        int startLimit,
        int redeemLimit) throws Exception {
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-" + UUID.randomUUID() + ".key")).secret());
        return new LinkingService(
            new LinkAttemptRepository(db),
            hmac,
            new LinkingCodeGenerator(),
            clock,
            new SlidingWindowRateLimiter(startLimit, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(redeemLimit, Duration.ofMinutes(1), clock));
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    void rateLimiterEnforcesHardMemoryBoundAndEvictsExpiredKeys() {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(40_000));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(1, Duration.ofMinutes(1), clock, 2);

        assertTrue(limiter.tryAcquire("k1"));
        assertTrue(limiter.tryAcquire("k2"));
        assertEquals(2, limiter.trackedKeyCount());

        // Capacity exhausted with active keys: new key is rejected fail-closed.
        assertTrue(!limiter.tryAcquire("k3"));
        assertEquals(2, limiter.trackedKeyCount());

        // After window expires, expired keys are evicted and k3 is admitted.
        clock.advance(Duration.ofMinutes(2));
        assertTrue(limiter.tryAcquire("k3"));
        assertEquals(1, limiter.trackedKeyCount());
    }

    @Test
    void invalidIdentitiesAndActiveCancellationAreHandledCleanly() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(50_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-l1-m3.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, 10, 10);

            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                service.startLinking("not-a-snowflake").get(5, TimeUnit.SECONDS).status());
            assertEquals(LinkingService.RedeemResult.INVALID_IDENTITY,
                service.redeemCode("ABCD1234EFGH", new UUID(0L, 0L), "Steve").get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.RedeemResult.INVALID_IDENTITY,
                service.redeemCode("ABCD1234EFGH", UUID.randomUUID(), "NameLongerThan16Chars").get(5, TimeUnit.SECONDS));

            // M3: Unlink with active attempt only returns CANCELLED_ACTIVE_ONLY.
            service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.UnlinkOutcome.CANCELLED_ACTIVE_ONLY,
                service.unlinkByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS).state());

            // L-B & L-C: Invalid identities never silently appear as UNLINKED.
            for (String badSnowflake : new String[] { "0", "01234567890123456", "9999999999999999999" }) {
                assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                    service.startLinking(badSnowflake).get(5, TimeUnit.SECONDS).status());
                assertEquals(LinkingService.ConfirmResult.INVALID_IDENTITY,
                    service.confirmLinking(badSnowflake).get(5, TimeUnit.SECONDS));
                assertEquals(LinkingService.LinkState.INVALID_IDENTITY,
                    service.statusByDiscord(badSnowflake).get(5, TimeUnit.SECONDS).state());
                assertEquals(LinkingService.UnlinkOutcome.INVALID_IDENTITY,
                    service.unlinkByDiscord(badSnowflake).get(5, TimeUnit.SECONDS));
                assertThrows(ExecutionException.class,
                    () -> service.cancelActiveByDiscord(badSnowflake).get(5, TimeUnit.SECONDS));
            }
            UUID nilUuid = new UUID(0L, 0L);
            assertEquals(LinkingService.LinkState.INVALID_IDENTITY,
                service.statusByMinecraft(nilUuid).get(5, TimeUnit.SECONDS).state());
            assertEquals(LinkingService.UnlinkOutcome.INVALID_IDENTITY,
                service.unlinkByMinecraft(nilUuid).get(5, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class,
                () -> service.cancelActiveByMinecraft(nilUuid).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void customTtlsAndExactExpiryBoundaryAreEnforced() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(60_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-ttl.db"))) {
            db.initialize();
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-ttl.key")).secret());
            LinkAttemptRepository repo = new LinkAttemptRepository(db);

            assertThrows(IllegalArgumentException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ZERO, Duration.ofMinutes(5)));
            assertThrows(IllegalArgumentException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofMinutes(5), Duration.ofSeconds(-1)));

            LinkingService service = new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofSeconds(45), Duration.ofSeconds(90));

            LinkingService.StartLinkResult started = service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS);
            assertEquals(clock.instant().plusSeconds(45), started.expiresAt());

            // Exact expiry boundary: now == expiresAt => EXPIRED.
            clock.advance(Duration.ofSeconds(45));
            assertEquals(LinkingService.RedeemResult.EXPIRED,
                service.redeemCode(started.rawCode(), UUID.randomUUID(), "ExactBoundary").get(5, TimeUnit.SECONDS));

            // Test custom confirmation TTL (90s)
            LinkingService.StartLinkResult second = service.startLinking(DISCORD_2).get(5, TimeUnit.SECONDS);
            UUID mcUuid = UUID.randomUUID();
            assertEquals(LinkingService.RedeemResult.CLAIMED,
                service.redeemCode(second.rawCode(), mcUuid, "ConfTtlPlayer").get(5, TimeUnit.SECONDS));

            // At +90s exact boundary, confirmation is EXPIRED.
            clock.advance(Duration.ofSeconds(90));
            assertEquals(LinkingService.ConfirmResult.EXPIRED,
                service.confirmLinking(DISCORD_2).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void minecraftUuidActiveOnlyCancellationAndConcurrentRateLimiterWorkDeterministically() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(70_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-mc-cancel.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, 10, 10);

            LinkingService.StartLinkResult started = service.startLinking(DISCORD_1).get(5, TimeUnit.SECONDS);
            UUID mcUuid = UUID.randomUUID();
            assertEquals(LinkingService.RedeemResult.CLAIMED,
                service.redeemCode(started.rawCode(), mcUuid, "CancelMe").get(5, TimeUnit.SECONDS));

            assertEquals(LinkingService.UnlinkOutcome.CANCELLED_ACTIVE_ONLY,
                service.unlinkByMinecraft(mcUuid).get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByDiscord(DISCORD_1).get(5, TimeUnit.SECONDS).state());
        }

        // Concurrent SlidingWindowRateLimiter test
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(3, Duration.ofMinutes(1), clock, 10);
        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger acquired = new AtomicInteger();
        try {
            java.util.List<CompletableFuture<Void>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        if (limiter.tryAcquire("shared-key")) {
                            acquired.incrementAndGet();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, pool));
            }
            for (CompletableFuture<Void> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertEquals(3, acquired.get());
            assertFalse(limiter.tryAcquire("shared-key"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ttlEdgeCasesAreRejectedDeterministically() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(80_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-ttl-edges.db"))) {
            db.initialize();
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-ttledge.key")).secret());
            LinkAttemptRepository repo = new LinkAttemptRepository(db);
            // Null TTLs rejected.
            assertThrows(NullPointerException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                null, Duration.ofMinutes(5)));
            assertThrows(NullPointerException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofMinutes(5), null));
            // Sub-second TTLs rejected (would silently truncate at epoch-second storage).
            assertThrows(IllegalArgumentException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofMillis(500), Duration.ofMinutes(5)));
            assertThrows(IllegalArgumentException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofMinutes(5), Duration.ofMillis(1500)));
            // Astronomically large TTLs rejected (epoch-second / Instant overflow).
            assertThrows(IllegalArgumentException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofSeconds(Long.MAX_VALUE), Duration.ofMinutes(5)));
            assertThrows(IllegalArgumentException.class, () -> new LinkingService(
                repo, hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofMinutes(5), Duration.ofSeconds(Long.MAX_VALUE)));
        }
    }

    @Test
    void discordSnowflakeLengthAndRangeBoundariesAreEnforced() throws Exception {
        MutableClock clock = new MutableClock(Instant.ofEpochSecond(90_000));
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("domain-snowflake.db"))) {
            db.initialize();
            LinkingService service = newService(db, clock, 10, 10);

            // 16 digits: too short.
            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                service.startLinking("1234567890123456").get(5, TimeUnit.SECONDS).status());
            // Leading zero and all-zero invalid.
            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                service.startLinking("01234567890123456").get(5, TimeUnit.SECONDS).status());
            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                service.startLinking("000000000000000000").get(5, TimeUnit.SECONDS).status());
            // Overflow beyond Long.MAX_VALUE invalid.
            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                service.startLinking("9999999999999999999").get(5, TimeUnit.SECONDS).status());
            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY,
                service.startLinking("9223372036854775808").get(5, TimeUnit.SECONDS).status());

            // 17 digits valid.
            assertEquals(LinkingService.StartLinkStatus.CREATED,
                service.startLinking("10000000000000000").get(5, TimeUnit.SECONDS).status());
            // 19 digits valid.
            assertEquals(LinkingService.StartLinkStatus.CREATED,
                service.startLinking("1000000000000000001").get(5, TimeUnit.SECONDS).status());
            // Long.MAX_VALUE (19 digits) valid.
            assertEquals(LinkingService.StartLinkStatus.CREATED,
                service.startLinking("9223372036854775807").get(5, TimeUnit.SECONDS).status());

            // Same rules on other entry points.
            assertEquals(LinkingService.LinkState.INVALID_IDENTITY,
                service.statusByDiscord("1234567890123456").get(5, TimeUnit.SECONDS).state());
            assertEquals(LinkingService.ConfirmResult.INVALID_IDENTITY,
                service.confirmLinking("1234567890123456").get(5, TimeUnit.SECONDS));
            assertEquals(LinkingService.UnlinkOutcome.INVALID_IDENTITY,
                service.unlinkByDiscord("1234567890123456").get(5, TimeUnit.SECONDS));
        }
    }
}
