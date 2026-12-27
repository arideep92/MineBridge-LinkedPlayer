package com.minebridge.linkedplayer.domain;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkingAuthSecurityTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private LinkAttemptRepository repo;
    private LinkingService service;
    private final AtomicReference<PlayerAuthProvider.AuthResult> authState = new AtomicReference<>();
    private final List<AuditEvent> recordedAudits = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        db = new DatabaseManager(tempDir.resolve("test.db"), 5000);
        db.initialize();
        repo = new LinkAttemptRepository(db);
        recordedAudits.clear();
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T12:00:00Z"), ZoneOffset.UTC);
        service = new LinkingService(
            repo,
            new HmacDigestService("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)),
            new LinkingCodeGenerator(),
            clock,
            key -> true,
            key -> true,
            Duration.ofMinutes(5),
            Duration.ofMinutes(5),
            key -> true,
            key -> true,
            5,
            3,
            recordedAudits::add
        );
        service.setAuthVerifier(uuid -> CompletableFuture.completedFuture(authState.get()));
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.shutdown();
        }
    }

    @Test
    void rejectsCodeEntryWhenMinecraftPlayerBecomesUnauthenticatedOrUnknown() {
        UUID mcUuid = UUID.randomUUID();
        String discordId = "123456789012345678";
        authState.set(PlayerAuthProvider.AuthResult.authenticated(mcUuid));

        LinkingService.StartLinkResult started = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());

        // Player logs out before code is entered in Discord
        authState.set(PlayerAuthProvider.AuthResult.rejected("Not logged in"));
        LinkingService.EnterCodeOutcome outcome =
            service.enterCodeFromDiscord(started.rawCode(), discordId).join();
        assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE, outcome.result());
        assertTrue(repo.findLinkByDiscord(discordId).join().isEmpty());

        // UNKNOWN state also rejects
        authState.set(PlayerAuthProvider.AuthResult.authenticated(mcUuid));
        LinkingService.StartLinkResult second = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        authState.set(PlayerAuthProvider.AuthResult.unknown("API not ready"));
        LinkingService.EnterCodeOutcome unknownOutcome =
            service.enterCodeFromDiscord(second.rawCode(), discordId).join();
        assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE, unknownOutcome.result());
    }

    @Test
    void rejectsConfirmationWhenPlayerLosesAuthOrProviderUnavailableAfterCodeEntry() {
        UUID mcUuid = UUID.randomUUID();
        String discordId = "123456789012345678";
        authState.set(PlayerAuthProvider.AuthResult.authenticated(mcUuid));

        LinkingService.StartLinkResult started = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        LinkingService.EnterCodeOutcome entered =
            service.enterCodeFromDiscord(started.rawCode(), discordId).join();
        assertEquals(LinkingService.EnterCodeResult.ENTERED, entered.result());

        // Auth becomes PROVIDER_UNAVAILABLE right before confirmation
        authState.set(PlayerAuthProvider.AuthResult.unavailable("Plugin disabled"));
        assertEquals(LinkingService.ConfirmResult.NOT_FOUND,
            service.confirmLinkingAttempt(entered.attemptId(), discordId).join());
        assertTrue(repo.findLinkByDiscord(discordId).join().isEmpty());
    }

    @Test
    void logoutCancelsPendingConfirmationAndConcurrentConfirmsNeverDuplicate() throws Exception {
        UUID mcUuid = UUID.randomUUID();
        String discordId = "123456789012345678";
        authState.set(PlayerAuthProvider.AuthResult.authenticated(mcUuid));

        LinkingService.StartLinkResult started = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        LinkingService.EnterCodeOutcome entered =
            service.enterCodeFromDiscord(started.rawCode(), discordId).join();
        assertEquals(LinkingService.EnterCodeResult.ENTERED, entered.result());

        // Logout cancels active attempt
        assertTrue(service.cancelActiveByMinecraft(mcUuid).join() >= 1);
        assertEquals(LinkingService.ConfirmResult.NOT_FOUND,
            service.confirmLinkingAttempt(entered.attemptId(), discordId).join());

        // Re-start and test concurrent confirmations
        LinkingService.StartLinkResult restart = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        LinkingService.EnterCodeOutcome entered2 =
            service.enterCodeFromDiscord(restart.rawCode(), discordId).join();
        assertEquals(LinkingService.EnterCodeResult.ENTERED, entered2.result());

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        List<CompletableFuture<LinkingService.ConfirmResult>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    gate.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return service.confirmLinkingAttempt(entered2.attemptId(), discordId).join();
            }, pool));
        }
        gate.countDown();
        int confirmed = 0;
        for (var f : futures) {
            LinkingService.ConfirmResult r = f.get(5, TimeUnit.SECONDS);
            if (r == LinkingService.ConfirmResult.CONFIRMED || r == LinkingService.ConfirmResult.ALREADY_LINKED) {
                confirmed++;
            }
        }
        pool.shutdownNow();
        assertTrue(confirmed >= 1);
        assertFalse(repo.findLinkByDiscord(discordId).join().isEmpty());
    }

    @Test
    void codeGenerationRejectsUnauthenticatedUnknownUnavailableAndExceptionsWithoutPersisting() {
        UUID mcUuid = UUID.randomUUID();
        List<PlayerAuthProvider.AuthResult> rejectedStates = List.of(
            PlayerAuthProvider.AuthResult.rejected("not logged in"),
            PlayerAuthProvider.AuthResult.unknown("api not ready"),
            PlayerAuthProvider.AuthResult.unavailable("provider disabled"),
            PlayerAuthProvider.AuthResult.authenticated(UUID.randomUUID()) // mismatched UUID
        );
        for (PlayerAuthProvider.AuthResult state : rejectedStates) {
            authState.set(state);
            LinkingService.StartLinkResult res = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
            assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY, res.status());
            assertTrue(res.rawCode() == null);
            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByMinecraft(mcUuid).join().state());
        }

        // Synchronous exception from verifier fails closed
        service.setAuthVerifier(uuid -> { throw new RuntimeException("sync boom"); });
        LinkingService.StartLinkResult syncFail = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY, syncFail.status());

        // Async failed future from verifier fails closed
        service.setAuthVerifier(uuid -> CompletableFuture.failedFuture(new IllegalStateException("async boom")));
        LinkingService.StartLinkResult asyncFail = service.startLinkingFromMinecraft(mcUuid, "Steve").join();
        assertEquals(LinkingService.StartLinkStatus.INVALID_IDENTITY, asyncFail.status());

        assertTrue(recordedAudits.stream().anyMatch(e -> AuditEvents.AUTH_FAILURE.equals(e.eventType())));
        assertEquals(LinkingService.LinkState.UNLINKED, service.statusByMinecraft(mcUuid).join().state());
    }

    @Test
    void legacyRedeemRejectsUnauthenticatedAndConcurrentCodeGenerationEnforcesSingleActive() throws Exception {
        UUID mcUuid = UUID.randomUUID();
        String discordId = "123456789012345678";
        LinkingService.StartLinkResult discordStarted = service.startLinking(discordId).join();

        authState.set(PlayerAuthProvider.AuthResult.rejected("not logged in"));
        assertEquals(LinkingService.RedeemResult.INVALID_OR_UNAVAILABLE,
            service.redeemCode(discordStarted.rawCode(), mcUuid, "Steve").join());

        authState.set(PlayerAuthProvider.AuthResult.unknown("api not ready"));
        assertEquals(LinkingService.RedeemResult.INVALID_OR_UNAVAILABLE,
            service.redeemCode(discordStarted.rawCode(), mcUuid, "Steve").join());

        // Cancel Discord-first attempt and test concurrent Minecraft-first code generation
        service.unlinkByDiscord(discordId).join();
        authState.set(PlayerAuthProvider.AuthResult.authenticated(mcUuid));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch startGate = new CountDownLatch(1);
        List<CompletableFuture<LinkingService.StartLinkResult>> starts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            starts.add(CompletableFuture.supplyAsync(() -> {
                try {
                    startGate.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return service.startLinkingFromMinecraft(mcUuid, "Steve").join();
            }, pool));
        }
        startGate.countDown();
        int created = 0;
        String issuedCode = null;
        for (var f : starts) {
            var res = f.get(5, TimeUnit.SECONDS);
            if (res.status() == LinkingService.StartLinkStatus.CREATED) {
                created++;
                issuedCode = res.rawCode();
            }
        }
        pool.shutdownNow();
        assertEquals(1, created);
        assertTrue(issuedCode != null);
        // Raw code must never appear in audit details
        final String secretCode = issuedCode;
        assertTrue(recordedAudits.stream()
            .noneMatch(e -> e.detail() != null && e.detail().contains(secretCode)));

        // Cancel and verify old code cannot be replayed
        assertEquals(1, service.cancelActiveByMinecraft(mcUuid).join());
        assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE,
            service.enterCodeFromDiscord(issuedCode, discordId).join().result());
    }
}
