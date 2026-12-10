package com.minebridge.linkedplayer.discord;

import com.minebridge.linkedplayer.domain.AuditLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Gateway tests with a fake Discord role gateway. These do NOT prove real
 * Discord role assignment works in production: the production gateway is
 * {@link UnavailableDiscordRoleGateway} until MineBridge Core exposes a
 * role-management API.
 */
class RoleSyncServiceTest {
    private final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    private static final class FakeGateway implements DiscordRoleGateway {
        final Deque<Result> grantResults = new LinkedBlockingDeque<>();
        final Deque<Result> removeResults = new LinkedBlockingDeque<>();
        final AtomicInteger grantCalls = new AtomicInteger();
        final AtomicInteger removeCalls = new AtomicInteger();

        @Override
        public CompletableFuture<Result> grantRole(long guildId, long roleId, String discordUserId) {
            grantCalls.incrementAndGet();
            Result r = grantResults.poll();
            return CompletableFuture.completedFuture(r != null ? r : Result.success());
        }

        @Override
        public CompletableFuture<Result> removeRole(long guildId, long roleId, String discordUserId) {
            removeCalls.incrementAndGet();
            Result r = removeResults.poll();
            return CompletableFuture.completedFuture(r != null ? r : Result.success());
        }
    }

    private RoleSyncService service(DiscordRoleGateway gateway, boolean enabled,
                                    boolean removeOnUnlink, int maxRetries) {
        return new RoleSyncService(enabled, 111L, 222L, removeOnUnlink, maxRetries, 1,
            gateway, AuditLogger.NOOP, Clock.systemUTC(), scheduler);
    }

    @Test
    void grantSuccessIsReported() throws Exception {
        FakeGateway gateway = new FakeGateway();
        var result = service(gateway, true, true, 3)
            .grantOnLink("100000000000000001", "uuid").get(5, TimeUnit.SECONDS);
        assertEquals(RoleSyncService.RoleSyncResult.Status.GRANTED, result.status());
        assertEquals(1, gateway.grantCalls.get());
    }

    @Test
    void unavailableIsExplicitAndNotRetried() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.grantResults.add(DiscordRoleGateway.Result.unavailable("no core api"));
        var result = service(gateway, true, true, 3)
            .grantOnLink("100000000000000001", "uuid").get(5, TimeUnit.SECONDS);
        assertEquals(RoleSyncService.RoleSyncResult.Status.UNAVAILABLE, result.status());
        assertEquals(1, gateway.grantCalls.get());
    }

    @Test
    void transientFailureIsRetriedUntilSuccess() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.grantResults.add(DiscordRoleGateway.Result.failed("boom"));
        gateway.grantResults.add(DiscordRoleGateway.Result.failed("boom"));
        gateway.grantResults.add(DiscordRoleGateway.Result.success());
        var result = service(gateway, true, true, 3)
            .grantOnLink("100000000000000001", "uuid").get(5, TimeUnit.SECONDS);
        assertEquals(RoleSyncService.RoleSyncResult.Status.GRANTED, result.status());
        assertEquals(3, gateway.grantCalls.get());
    }

    @Test
    void persistentFailureIsReportedAsFailedNotSuccess() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.grantResults.add(DiscordRoleGateway.Result.failed("boom"));
        gateway.grantResults.add(DiscordRoleGateway.Result.failed("boom"));
        var result = service(gateway, true, true, 1)
            .grantOnLink("100000000000000001", "uuid").get(5, TimeUnit.SECONDS);
        assertEquals(RoleSyncService.RoleSyncResult.Status.FAILED, result.status());
        assertEquals(2, gateway.grantCalls.get());
    }

    @Test
    void retryExecutorRejectionCompletesAsFailedInsteadOfLeavingOperationPending()
        throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.grantResults.add(DiscordRoleGateway.Result.failed("temporary failure"));
        scheduler.shutdownNow();

        var result = service(gateway, true, true, 1)
            .grantOnLink("100000000000000001", "uuid").get(5, TimeUnit.SECONDS);

        assertEquals(RoleSyncService.RoleSyncResult.Status.FAILED, result.status());
        assertEquals(1, gateway.grantCalls.get());
    }

    @Test
    void shutdownCompletesInFlightRetryWithoutReportingSuccess() throws Exception {
        FakeGateway gateway = new FakeGateway();
        gateway.grantResults.add(DiscordRoleGateway.Result.failed("temporary failure"));
        ScheduledExecutorService retryScheduler = Executors.newSingleThreadScheduledExecutor();
        RoleSyncService service = new RoleSyncService(
            true, 111L, 222L, true, 1, 60_000,
            gateway, AuditLogger.NOOP, Clock.systemUTC(), retryScheduler);
        try {
            CompletableFuture<RoleSyncService.RoleSyncResult> pending =
                service.grantOnLink("100000000000000001", "uuid");
            service.shutdown();

            var result = pending.get(1, TimeUnit.SECONDS);
            assertEquals(RoleSyncService.RoleSyncResult.Status.FAILED, result.status());
            assertEquals(1, gateway.grantCalls.get());
        } finally {
            service.shutdown();
            retryScheduler.shutdownNow();
        }
    }

    @Test
    void disabledAndRemoveOnUnlinkFalseSkipGateway() throws Exception {
        FakeGateway gateway = new FakeGateway();
        assertEquals(RoleSyncService.RoleSyncResult.Status.SKIPPED_DISABLED,
            service(gateway, false, true, 3).grantOnLink("1", "uuid").get(5, TimeUnit.SECONDS).status());
        assertEquals(RoleSyncService.RoleSyncResult.Status.SKIPPED_DISABLED,
            service(gateway, true, false, 3).removeOnUnlink("1", "uuid").get(5, TimeUnit.SECONDS).status());
        assertEquals(0, gateway.grantCalls.get());
        assertEquals(0, gateway.removeCalls.get());
    }

    @Test
    void productionUnavailableGatewayNeverReportsSuccess() throws Exception {
        var result = service(new UnavailableDiscordRoleGateway(), true, true, 3)
            .grantOnLink("100000000000000001", "uuid").get(5, TimeUnit.SECONDS);
        assertEquals(RoleSyncService.RoleSyncResult.Status.UNAVAILABLE, result.status());
    }
}
