package com.minebridge.linkedplayer.domain;

import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Transport-independent domain service for Minecraft-Discord account linking.
 */
public final class LinkingService {
    public static final Duration CODE_TTL = Duration.ofMinutes(5);
    public static final Duration CONFIRMATION_TTL = Duration.ofMinutes(5);

    private final LinkAttemptRepository repository;
    private final HmacDigestService digestService;
    private final LinkingCodeGenerator codeGenerator;
    private final Clock clock;
    private final RateLimiter discordStartLimiter;
    private final RateLimiter minecraftRedeemLimiter;
    private final Duration codeTtl;
    private final Duration confirmationTtl;

    /**
     * Compatibility constructor using the default TTLs ({@link #CODE_TTL},
     * {@link #CONFIRMATION_TTL}).
     *
     * <p>Phase 2B-2 production runtime wiring must use the constructor that
     * receives the configured code TTL and confirmation TTL from
     * {@code LinkedPlayerConfig}; adapters and runtime must not introduce
     * additional hardcoded TTL values.
     */
    /**
     * Compatibility constructor using default 5-minute TTLs.
     *
     * <p><strong>Phase 2B-2 requirement:</strong> Production runtime wiring
     * must use {@link #LinkingService(LinkAttemptRepository, HmacDigestService,
     * LinkingCodeGenerator, Clock, RateLimiter, RateLimiter, Duration, Duration)}
     * with the configured code and confirmation TTLs from {@code LinkedPlayerConfig}.
     */
    public LinkingService(
        LinkAttemptRepository repository,
        HmacDigestService digestService,
        LinkingCodeGenerator codeGenerator,
        Clock clock,
        RateLimiter discordStartLimiter,
        RateLimiter minecraftRedeemLimiter) {
        this(repository, digestService, codeGenerator, clock,
            discordStartLimiter, minecraftRedeemLimiter, CODE_TTL, CONFIRMATION_TTL);
    }

    public LinkingService(
        LinkAttemptRepository repository,
        HmacDigestService digestService,
        LinkingCodeGenerator codeGenerator,
        Clock clock,
        RateLimiter discordStartLimiter,
        RateLimiter minecraftRedeemLimiter,
        Duration codeTtl,
        Duration confirmationTtl) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.digestService = Objects.requireNonNull(digestService, "digestService");
        this.codeGenerator = Objects.requireNonNull(codeGenerator, "codeGenerator");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.discordStartLimiter = Objects.requireNonNull(discordStartLimiter, "discordStartLimiter");
        this.minecraftRedeemLimiter = Objects.requireNonNull(minecraftRedeemLimiter, "minecraftRedeemLimiter");
        this.codeTtl = validateTtl(codeTtl, "codeTtl");
        this.confirmationTtl = validateTtl(confirmationTtl, "confirmationTtl");
    }

    private static Duration validateTtl(Duration ttl, String name) {
        Objects.requireNonNull(ttl, name);
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException(name + " must be strictly positive");
        }
        if (ttl.getNano() != 0) {
            // Expiry is persisted at epoch-second granularity; sub-second TTLs
            // would silently truncate. Reject them instead of rounding.
            throw new IllegalArgumentException(name + " must be a whole number of seconds");
        }
        try {
            Instant base = Instant.now();
            // Ensure adding to current epoch seconds cannot overflow 64-bit
            // seconds, and that the resulting timestamp is within Instant range.
            Math.addExact(base.getEpochSecond(), ttl.getSeconds());
            base.plus(ttl);
        } catch (ArithmeticException | java.time.DateTimeException overflow) {
            throw new IllegalArgumentException(name + " exceeds supported duration range", overflow);
        }
        return ttl;
    }

    public CompletableFuture<StartLinkResult> startLinking(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(
                new StartLinkResult(StartLinkStatus.INVALID_IDENTITY, null, null));
        }
        if (!discordStartLimiter.tryAcquire(discordUserId)) {
            return CompletableFuture.completedFuture(
                new StartLinkResult(StartLinkStatus.RATE_LIMITED, null, null));
        }

        Instant now = clock.instant();
        Instant expiresAt = now.plus(codeTtl);
        String rawCode = codeGenerator.generate();
        byte[] digest = digestService.digest(rawCode);
        String attemptId = UUID.randomUUID().toString();

        return repository.createPending(attemptId, discordUserId, digest, now, expiresAt)
            .thenApply(created -> created
                ? new StartLinkResult(StartLinkStatus.CREATED, rawCode, expiresAt)
                : new StartLinkResult(StartLinkStatus.CONFLICT, null, null));
    }

    public CompletableFuture<RedeemResult> redeemCode(
        String rawCode,
        UUID minecraftUuid,
        String playerName) {
        if (!isValidMinecraftUuid(minecraftUuid) || !isValidPlayerName(playerName)) {
            return CompletableFuture.completedFuture(RedeemResult.INVALID_IDENTITY);
        }
        if (!minecraftRedeemLimiter.tryAcquire(minecraftUuid.toString())) {
            return CompletableFuture.completedFuture(RedeemResult.RATE_LIMITED);
        }

        Optional<String> normalized = CodeNormalizer.normalize(rawCode);
        if (normalized.isEmpty()) {
            return CompletableFuture.completedFuture(RedeemResult.INVALID_CODE);
        }

        Instant now = clock.instant();
        Instant confirmationExpiresAt = now.plus(confirmationTtl);
        byte[] digest = digestService.digest(normalized.get());

        return repository.claimByDigest(
                digest,
                minecraftUuid.toString(),
                playerName,
                now,
                confirmationExpiresAt)
            .thenApply(result -> switch (result) {
                case CLAIMED -> RedeemResult.CLAIMED;
                case EXPIRED -> RedeemResult.EXPIRED;
                case CONFLICT -> RedeemResult.CONFLICT;
                case NOT_FOUND, INVALID_STATE -> RedeemResult.INVALID_OR_UNAVAILABLE;
            });
    }

    public CompletableFuture<ConfirmResult> confirmLinking(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(ConfirmResult.INVALID_IDENTITY);
        }
        return repository.confirmByDiscord(discordUserId, clock::instant)
            .thenApply(result -> switch (result) {
                case CONFIRMED -> ConfirmResult.CONFIRMED;
                case ALREADY_LINKED -> ConfirmResult.ALREADY_LINKED;
                case EXPIRED -> ConfirmResult.EXPIRED;
                case CONFLICT -> ConfirmResult.CONFLICT;
                case NOT_FOUND, UNAUTHORIZED, INVALID_STATE -> ConfirmResult.NOT_FOUND;
            });
    }

    public CompletableFuture<LinkStatus> statusByDiscord(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(LinkStatus.invalidIdentity());
        }
        Instant now = clock.instant();
        return repository.findLinkByDiscord(discordUserId)
            .thenCompose(link -> {
                if (link.isPresent()) {
                    return CompletableFuture.completedFuture(
                        LinkStatus.linked(
                            link.get().discordSnowflake(),
                            UUID.fromString(link.get().minecraftUuid()),
                            link.get().linkedAt()));
                }
                return repository.findActiveAttemptByDiscord(discordUserId, now)
                    .thenApply(active -> active.isPresent()
                        ? LinkStatus.pending(active.get().state())
                        : LinkStatus.unlinked());
            });
    }

    public CompletableFuture<LinkStatus> statusByMinecraft(UUID minecraftUuid) {
        if (!isValidMinecraftUuid(minecraftUuid)) {
            return CompletableFuture.completedFuture(LinkStatus.invalidIdentity());
        }
        return repository.findLinkByUuid(minecraftUuid.toString())
            .thenApply(link -> link
                .map(found -> LinkStatus.linked(
                    found.discordSnowflake(),
                    UUID.fromString(found.minecraftUuid()),
                    found.linkedAt()))
                .orElseGet(LinkStatus::unlinked));
    }

    public CompletableFuture<Integer> cancelActiveByDiscord(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Invalid Discord snowflake"));
        }
        return repository.cancelActiveForDiscord(discordUserId, clock.instant());
    }

    public CompletableFuture<Integer> cancelActiveByMinecraft(UUID minecraftUuid) {
        if (!isValidMinecraftUuid(minecraftUuid)) {
            return CompletableFuture.failedFuture(
                new IllegalArgumentException("Invalid Minecraft UUID"));
        }
        return repository.cancelActiveForUuid(minecraftUuid.toString(), clock.instant());
    }

    public CompletableFuture<UnlinkOutcome> unlinkByDiscord(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(UnlinkOutcome.INVALID_IDENTITY);
        }
        return repository.unlinkByDiscord(
                discordUserId,
                "DISCORD_SELF",
                discordUserId,
                "self-unlink",
                clock.instant())
            .thenApply(LinkingService::mapUnlinkResult);
    }

    public CompletableFuture<UnlinkOutcome> unlinkByMinecraft(UUID minecraftUuid) {
        if (!isValidMinecraftUuid(minecraftUuid)) {
            return CompletableFuture.completedFuture(UnlinkOutcome.INVALID_IDENTITY);
        }
        return repository.unlinkByUuid(
                minecraftUuid.toString(),
                "MINECRAFT_SELF",
                minecraftUuid.toString(),
                "self-unlink",
                clock.instant())
            .thenApply(LinkingService::mapUnlinkResult);
    }

    public CompletableFuture<UnlinkOutcome> unlinkByMinecraftAdmin(
        UUID targetMinecraftUuid,
        String adminActorId,
        String reason) {
        if (!isValidMinecraftUuid(targetMinecraftUuid)
            || adminActorId == null || adminActorId.isBlank()
            || reason == null || reason.isBlank() || reason.length() > 256) {
            return CompletableFuture.completedFuture(UnlinkOutcome.INVALID_IDENTITY);
        }
        return repository.unlinkByUuid(
                targetMinecraftUuid.toString(),
                "MINECRAFT_ADMIN",
                adminActorId,
                reason,
                clock.instant())
            .thenApply(LinkingService::mapUnlinkResult);
    }

    private static UnlinkOutcome mapUnlinkResult(LinkAttemptRepository.UnlinkResult result) {
        return switch (result) {
            case UNLINKED -> UnlinkOutcome.UNLINKED;
            case CANCELLED_ACTIVE_ONLY -> UnlinkOutcome.CANCELLED_ACTIVE_ONLY;
            case NOT_LINKED -> UnlinkOutcome.NOT_LINKED;
        };
    }

    private static boolean isValidDiscordSnowflake(String discordUserId) {
        if (discordUserId == null || discordUserId.length() < 17 || discordUserId.length() > 19
                || discordUserId.charAt(0) == '0') {
            return false;
        }
        for (int i = 0; i < discordUserId.length(); i++) {
            char c = discordUserId.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            return Long.parseLong(discordUserId) > 0L;
        } catch (NumberFormatException outOfRange) {
            return false;
        }
    }

    private static boolean isValidMinecraftUuid(UUID minecraftUuid) {
        return minecraftUuid != null
            && (minecraftUuid.getMostSignificantBits() != 0L
                || minecraftUuid.getLeastSignificantBits() != 0L);
    }

    private static boolean isValidPlayerName(String playerName) {
        return playerName != null && !playerName.isBlank() && playerName.length() <= 16;
    }

    public enum StartLinkStatus {
        CREATED,
        CONFLICT,
        RATE_LIMITED,
        INVALID_IDENTITY
    }

    public record StartLinkResult(StartLinkStatus status, String rawCode, Instant expiresAt) {
    }

    /**
     * Transport-layer security requirement (L2): Discord and Minecraft adapters
     * must not distinguish {@link #EXPIRED} from {@link #INVALID_OR_UNAVAILABLE}
     * in user-facing responses.
     */
    public enum RedeemResult {
        CLAIMED,
        INVALID_CODE,
        INVALID_OR_UNAVAILABLE,
        EXPIRED,
        CONFLICT,
        RATE_LIMITED,
        INVALID_IDENTITY
    }

    public enum ConfirmResult {
        CONFIRMED,
        ALREADY_LINKED,
        EXPIRED,
        CONFLICT,
        NOT_FOUND,
        INVALID_IDENTITY
    }

    public enum LinkState {
        LINKED,
        PENDING,
        UNLINKED,
        INVALID_IDENTITY
    }

    public record LinkStatus(
        LinkState state,
        String discordUserId,
        UUID minecraftUuid,
        Instant linkedAt,
        String pendingStage) {

        public static LinkStatus linked(String discordUserId, UUID minecraftUuid, Instant linkedAt) {
            return new LinkStatus(LinkState.LINKED, discordUserId, minecraftUuid, linkedAt, null);
        }

        public static LinkStatus pending(String pendingStage) {
            return new LinkStatus(LinkState.PENDING, null, null, null, pendingStage);
        }

        public static LinkStatus unlinked() {
            return new LinkStatus(LinkState.UNLINKED, null, null, null, null);
        }

        public static LinkStatus invalidIdentity() {
            return new LinkStatus(LinkState.INVALID_IDENTITY, null, null, null, null);
        }
    }

    public enum UnlinkOutcome {
        UNLINKED,
        CANCELLED_ACTIVE_ONLY,
        NOT_LINKED,
        INVALID_IDENTITY
    }
}
