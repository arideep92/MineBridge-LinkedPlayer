package com.minebridge.linkedplayer.domain;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Transport-independent domain service for Minecraft-Discord account linking.
 */
public final class LinkingService {
    @FunctionalInterface
    public interface MinecraftAuthVerifier {
        CompletableFuture<PlayerAuthProvider.AuthResult> verify(UUID minecraftUuid);
    }
    private static final Logger LOGGER = Logger.getLogger(LinkingService.class.getName());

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
    private final RateLimiter minecraftStartLimiter;
    private final RateLimiter discordCodeEntryLimiter;
    private final int maxCodeGenerationAttempts;
    private final int maxFailedEntriesPerCode;
    private final AuditLogger auditLogger;
    private volatile MinecraftAuthVerifier authVerifier =
        uuid -> CompletableFuture.completedFuture(PlayerAuthProvider.AuthResult.authenticated(uuid));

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
        this(repository, digestService, codeGenerator, clock,
            discordStartLimiter, minecraftRedeemLimiter, codeTtl, confirmationTtl,
            minecraftRedeemLimiter, discordStartLimiter, 5, 3, AuditLogger.NOOP);
    }

    public LinkingService(
        LinkAttemptRepository repository,
        HmacDigestService digestService,
        LinkingCodeGenerator codeGenerator,
        Clock clock,
        RateLimiter discordStartLimiter,
        RateLimiter minecraftRedeemLimiter,
        Duration codeTtl,
        Duration confirmationTtl,
        RateLimiter minecraftStartLimiter,
        RateLimiter discordCodeEntryLimiter,
        int maxCodeGenerationAttempts,
        int maxFailedEntriesPerCode,
        AuditLogger auditLogger) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.digestService = Objects.requireNonNull(digestService, "digestService");
        this.codeGenerator = Objects.requireNonNull(codeGenerator, "codeGenerator");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.discordStartLimiter = Objects.requireNonNull(discordStartLimiter, "discordStartLimiter");
        this.minecraftRedeemLimiter = Objects.requireNonNull(minecraftRedeemLimiter, "minecraftRedeemLimiter");
        this.codeTtl = validateTtl(codeTtl, "codeTtl");
        this.confirmationTtl = validateTtl(confirmationTtl, "confirmationTtl");
        this.minecraftStartLimiter = Objects.requireNonNull(minecraftStartLimiter, "minecraftStartLimiter");
        this.discordCodeEntryLimiter = Objects.requireNonNull(discordCodeEntryLimiter, "discordCodeEntryLimiter");
        if (maxCodeGenerationAttempts < 1) {
            throw new IllegalArgumentException("maxCodeGenerationAttempts must be >= 1");
        }
        if (maxFailedEntriesPerCode < 0) {
            throw new IllegalArgumentException("maxFailedEntriesPerCode must be >= 0");
        }
        this.maxCodeGenerationAttempts = maxCodeGenerationAttempts;
        this.maxFailedEntriesPerCode = maxFailedEntriesPerCode;
        this.auditLogger = Objects.requireNonNull(auditLogger, "auditLogger");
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
            .thenApply(created -> {
                if (created) {
                    audit(AuditEvents.LINK_STARTED, AuditEvent.SUCCESS, discordUserId, null,
                        "DISCORD_SELF", discordUserId, "discord-initiated-legacy");
                    return new StartLinkResult(StartLinkStatus.CREATED, rawCode, expiresAt);
                }
                audit(AuditEvents.LINK_STARTED, AuditEvent.REJECTED, discordUserId, null,
                    "DISCORD_SELF", discordUserId, "discord-initiated-legacy-conflict");
                return new StartLinkResult(StartLinkStatus.CONFLICT, null, null);
            });
    }

    public CompletableFuture<RedeemResult> redeemCode(
        String rawCode,
        UUID minecraftUuid,
        String playerName) {
        if (!isValidMinecraftUuid(minecraftUuid) || !isValidPlayerName(playerName)) {
            return CompletableFuture.completedFuture(RedeemResult.INVALID_IDENTITY);
        }
        return safeVerifyAuth(minecraftUuid).thenCompose(auth -> {
            if (!isStrictlyAuthenticated(auth, minecraftUuid)) {
                audit(AuditEvents.AUTH_FAILURE, AuditEvent.REJECTED, null,
                    minecraftUuid.toString(), "MINECRAFT_SELF", minecraftUuid.toString(),
                    "legacy-redeem;minecraft-auth-" + authStateLabel(auth));
                return CompletableFuture.completedFuture(RedeemResult.INVALID_OR_UNAVAILABLE);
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
                .thenApply(result -> {
                    RedeemResult mapped = switch (result) {
                        case CLAIMED -> RedeemResult.CLAIMED;
                        case EXPIRED -> RedeemResult.EXPIRED;
                        case CONFLICT -> RedeemResult.CONFLICT;
                        case NOT_FOUND, INVALID_STATE -> RedeemResult.INVALID_OR_UNAVAILABLE;
                    };
                    if (mapped == RedeemResult.CLAIMED) {
                        audit(AuditEvents.CODE_ACCEPTED, AuditEvent.SUCCESS, null,
                            minecraftUuid.toString(), "MINECRAFT_SELF",
                            minecraftUuid.toString(), "legacy-redeem");
                    } else {
                        audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, null,
                            minecraftUuid.toString(), "MINECRAFT_SELF",
                            minecraftUuid.toString(),
                            "legacy-redeem:" + mapped.name().toLowerCase(Locale.ROOT));
                    }
                    return mapped;
                });
        });
    }

    public void setAuthVerifier(MinecraftAuthVerifier authVerifier) {
        this.authVerifier = Objects.requireNonNull(authVerifier, "authVerifier");
    }

    public CompletableFuture<ConfirmResult> confirmLinking(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(ConfirmResult.INVALID_IDENTITY);
        }
        return verifyActiveMinecraftBeforeConfirm(discordUserId, "confirm-command")
            .thenCompose(allowed -> {
                if (!allowed) {
                    return CompletableFuture.completedFuture(ConfirmResult.NOT_FOUND);
                }
                return repository.confirmByDiscord(discordUserId, clock::instant)
                    .thenCompose(result -> {
                        ConfirmResult mapped = switch (result) {
                            case CONFIRMED -> ConfirmResult.CONFIRMED;
                            case ALREADY_LINKED -> ConfirmResult.ALREADY_LINKED;
                            case EXPIRED -> ConfirmResult.EXPIRED;
                            case CONFLICT -> ConfirmResult.CONFLICT;
                            case NOT_FOUND, UNAUTHORIZED, INVALID_STATE -> ConfirmResult.NOT_FOUND;
                        };
                        if (mapped == ConfirmResult.CONFIRMED || mapped == ConfirmResult.ALREADY_LINKED) {
                            return repository.findLinkByDiscord(discordUserId)
                                .thenApply(link -> {
                                    audit(AuditEvents.LINK_CONFIRMED, AuditEvent.SUCCESS, discordUserId,
                                        link.map(LinkAttemptRepository.PermanentLink::minecraftUuid).orElse(null),
                                        "DISCORD_SELF", discordUserId, "confirm-command");
                                    return mapped;
                                });
                        }
                        return CompletableFuture.completedFuture(mapped);
                    });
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
            .thenCompose(link -> {
                if (link.isPresent()) {
                    return CompletableFuture.completedFuture(LinkStatus.linked(
                        link.get().discordSnowflake(),
                        UUID.fromString(link.get().minecraftUuid()),
                        link.get().linkedAt()));
                }
                return repository.findActiveAttemptByUuid(minecraftUuid.toString(), clock.instant())
                    .thenApply(active -> active.isPresent()
                        ? LinkStatus.pending(active.get().state())
                        : LinkStatus.unlinked());
            });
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
        return repository.findLinkByDiscord(discordUserId)
            .thenCompose(prior -> repository.unlinkByDiscord(
                    discordUserId,
                    "DISCORD_SELF",
                    discordUserId,
                    "self-unlink",
                    clock.instant())
                .thenApply(result -> {
                    UnlinkOutcome outcome = mapUnlinkResult(result);
                    if (outcome == UnlinkOutcome.UNLINKED) {
                        audit(AuditEvents.LINK_REMOVED, AuditEvent.SUCCESS, discordUserId,
                            prior.map(LinkAttemptRepository.PermanentLink::minecraftUuid).orElse(null),
                            "DISCORD_SELF", discordUserId, "self-unlink");
                    }
                    return outcome;
                }));
    }

    public CompletableFuture<UnlinkOutcome> unlinkByMinecraft(UUID minecraftUuid) {
        if (!isValidMinecraftUuid(minecraftUuid)) {
            return CompletableFuture.completedFuture(UnlinkOutcome.INVALID_IDENTITY);
        }
        return repository.findLinkByUuid(minecraftUuid.toString())
            .thenCompose(prior -> repository.unlinkByUuid(
                    minecraftUuid.toString(),
                    "MINECRAFT_SELF",
                    minecraftUuid.toString(),
                    "self-unlink",
                    clock.instant())
                .thenApply(result -> {
                    UnlinkOutcome outcome = mapUnlinkResult(result);
                    if (outcome == UnlinkOutcome.UNLINKED) {
                        audit(AuditEvents.LINK_REMOVED, AuditEvent.SUCCESS,
                            prior.map(LinkAttemptRepository.PermanentLink::discordSnowflake).orElse(null),
                            minecraftUuid.toString(),
                            "MINECRAFT_SELF", minecraftUuid.toString(), "self-unlink");
                    }
                    return outcome;
                }));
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

/**
     * Minecraft-first entry point: an authenticated Minecraft player requests
     * a six-digit code. The code is returned to the caller for private display
     * only; just its HMAC-SHA256 digest is persisted. Digest collisions are
     * retried with a fresh code up to the configured generation budget.
     */
    public CompletableFuture<StartLinkResult> startLinkingFromMinecraft(
        UUID minecraftUuid, String playerName) {
        if (!isValidMinecraftUuid(minecraftUuid) || !isValidPlayerName(playerName)) {
            return CompletableFuture.completedFuture(
                new StartLinkResult(StartLinkStatus.INVALID_IDENTITY, null, null));
        }
        return safeVerifyAuth(minecraftUuid).thenCompose(auth -> {
            if (!isStrictlyAuthenticated(auth, minecraftUuid)) {
                audit(AuditEvents.AUTH_FAILURE, AuditEvent.REJECTED, null,
                    minecraftUuid.toString(), "MINECRAFT_SELF", minecraftUuid.toString(),
                    "minecraft-link;minecraft-auth-" + authStateLabel(auth));
                return CompletableFuture.completedFuture(
                    new StartLinkResult(StartLinkStatus.INVALID_IDENTITY, null, null));
            }
            if (!minecraftStartLimiter.tryAcquire(minecraftUuid.toString())) {
                audit(AuditEvents.LINK_STARTED, AuditEvent.REJECTED, null,
                    minecraftUuid.toString(), "MINECRAFT_SELF", minecraftUuid.toString(),
                    "rate-limited");
                return CompletableFuture.completedFuture(
                    new StartLinkResult(StartLinkStatus.RATE_LIMITED, null, null));
            }
            return createMcAttempt(minecraftUuid, playerName, 0);
        });
    }

    private CompletableFuture<StartLinkResult> createMcAttempt(
        UUID minecraftUuid, String playerName, int generationAttempt) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(codeTtl);
        String rawCode = codeGenerator.generate();
        byte[] digest = digestService.digest(rawCode);
        String attemptId = UUID.randomUUID().toString();
        return repository.createPendingForMinecraft(
                attemptId, minecraftUuid.toString(), playerName, digest, now, expiresAt)
            .thenCompose(created -> switch (created) {
                case CREATED -> {
                    audit(AuditEvents.LINK_STARTED, AuditEvent.SUCCESS, null,
                        minecraftUuid.toString(), "MINECRAFT_SELF", minecraftUuid.toString(),
                        "minecraft-initiated");
                    yield CompletableFuture.completedFuture(
                        new StartLinkResult(StartLinkStatus.CREATED, rawCode, expiresAt));
                }
                case CODE_COLLISION -> {
                    if (generationAttempt + 1 < maxCodeGenerationAttempts) {
                        yield createMcAttempt(minecraftUuid, playerName, generationAttempt + 1);
                    }
                    audit(AuditEvents.LINK_STARTED, AuditEvent.FAILED,
                        null, minecraftUuid.toString(), "MINECRAFT_SELF",
                        minecraftUuid.toString(), "code-collision-exhausted");
                    yield CompletableFuture.completedFuture(
                        new StartLinkResult(StartLinkStatus.CONFLICT, null, null));
                }
                case CONFLICT -> {
                    audit(AuditEvents.LINK_STARTED, AuditEvent.REJECTED, null,
                        minecraftUuid.toString(), "MINECRAFT_SELF",
                        minecraftUuid.toString(), "already-linked-or-active");
                    yield CompletableFuture.completedFuture(
                        new StartLinkResult(StartLinkStatus.CONFLICT, null, null));
                }
            });
    }

    public enum EnterCodeResult {
        ENTERED, INVALID_OR_UNAVAILABLE, CONFLICT, ALREADY_LINKED,
        TOO_MANY_FAILURES, RATE_LIMITED, INVALID_IDENTITY
    }

    public record EnterCodeOutcome(
        EnterCodeResult result,
        String attemptId,
        UUID minecraftUuid,
        String playerName,
        Instant confirmationExpiresAt) {
        static EnterCodeOutcome of(EnterCodeResult result) {
            return new EnterCodeOutcome(result, null, null, null, null);
        }
    }

    /**
     * Discord-side code entry (e.g. via bot DM slash command): binds the
     * pending Minecraft attempt to this Discord user and moves it to the
     * confirmation stage. Wrong/expired/reused codes are indistinguishable
     * to the caller; every rejection is audit-logged without the raw code.
     */
    public CompletableFuture<EnterCodeOutcome> enterCodeFromDiscord(
        String rawCode, String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(
                EnterCodeOutcome.of(EnterCodeResult.INVALID_IDENTITY));
        }
        if (!discordCodeEntryLimiter.tryAcquire(discordUserId)) {
            audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId, null,
                "DISCORD_SELF", discordUserId, "rate-limited");
            return CompletableFuture.completedFuture(
                EnterCodeOutcome.of(EnterCodeResult.RATE_LIMITED));
        }
        Optional<String> normalized = CodeNormalizer.normalize(rawCode);
        if (normalized.isEmpty()) {
            audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId, null,
                "DISCORD_SELF", discordUserId, "malformed-code");
            return CompletableFuture.completedFuture(
                EnterCodeOutcome.of(EnterCodeResult.INVALID_OR_UNAVAILABLE));
        }
        Instant now = clock.instant();
        Instant confirmationExpiresAt = now.plus(confirmationTtl);
        byte[] digest = digestService.digest(normalized.get());
        return repository.enterCodeByDigest(
                digest, discordUserId, now, confirmationExpiresAt, maxFailedEntriesPerCode)
            .thenCompose(entry -> switch (entry.outcome()) {
                case ENTERED -> {
                    UUID mcUuid = entry.minecraftUuid() == null
                        ? null : UUID.fromString(entry.minecraftUuid());
                    if (mcUuid == null) {
                        yield CompletableFuture.completedFuture(
                            EnterCodeOutcome.of(EnterCodeResult.INVALID_OR_UNAVAILABLE));
                    }
                    yield safeVerifyAuth(mcUuid).thenCompose(auth -> {
                        if (isStrictlyAuthenticated(auth, mcUuid)) {
                            audit(AuditEvents.CODE_ACCEPTED, AuditEvent.SUCCESS, discordUserId,
                                entry.minecraftUuid(), "DISCORD_SELF", discordUserId,
                                "attempt-bound");
                            return CompletableFuture.completedFuture(
                                new EnterCodeOutcome(EnterCodeResult.ENTERED, entry.attemptId(),
                                    mcUuid, entry.playerName(), entry.confirmationExpiresAt()));
                        }
                        String stateLabel = authStateLabel(auth);
                        audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId,
                            entry.minecraftUuid(), "DISCORD_SELF", discordUserId,
                            "minecraft-auth-" + stateLabel);
                        return repository.cancelActiveForUuid(entry.minecraftUuid(), clock.instant())
                            .thenApply(ignored -> EnterCodeOutcome.of(EnterCodeResult.INVALID_OR_UNAVAILABLE));
                    });
                }
                case ALREADY_LINKED -> {
                    audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId, null,
                        "DISCORD_SELF", discordUserId, "already-linked");
                    yield CompletableFuture.completedFuture(
                        EnterCodeOutcome.of(EnterCodeResult.ALREADY_LINKED));
                }
                case CONFLICT -> {
                    audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId,
                        entry.minecraftUuid(), "DISCORD_SELF", discordUserId, "conflict");
                    yield CompletableFuture.completedFuture(
                        EnterCodeOutcome.of(EnterCodeResult.CONFLICT));
                }
                case TOO_MANY_FAILURES -> {
                    audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId,
                        entry.minecraftUuid(), "DISCORD_SELF", discordUserId,
                        "per-code-failure-limit");
                    yield CompletableFuture.completedFuture(
                        EnterCodeOutcome.of(EnterCodeResult.TOO_MANY_FAILURES));
                }
                case NOT_FOUND, EXPIRED, INVALID_STATE -> {
                    audit(AuditEvents.CODE_REJECTED, AuditEvent.REJECTED, discordUserId, null,
                        "DISCORD_SELF", discordUserId,
                        entry.outcome().name().toLowerCase(Locale.ROOT));
                    yield CompletableFuture.completedFuture(
                        EnterCodeOutcome.of(EnterCodeResult.INVALID_OR_UNAVAILABLE));
                }
            });
    }

    /**
     * Confirms one specific attempt. The repository verifies that
     * {@code discordUserId} is the attempt initiator, so a crafted confirm
     * for another user's attempt is UNAUTHORIZED (mapped to NOT_FOUND here).
     */
    public CompletableFuture<ConfirmResult> confirmLinkingAttempt(
        String attemptId, String discordUserId) {
        if (attemptId == null || attemptId.isBlank()
            || !isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(ConfirmResult.INVALID_IDENTITY);
        }
        return verifyActiveMinecraftBeforeConfirmAttempt(attemptId, discordUserId, "attemptId=" + attemptId)
            .thenCompose(allowed -> {
                if (!allowed) {
                    return CompletableFuture.completedFuture(ConfirmResult.NOT_FOUND);
                }
                return repository.confirm(attemptId, discordUserId, clock.instant())
                    .thenCompose(result -> {
                        ConfirmResult mapped = switch (result) {
                            case CONFIRMED -> ConfirmResult.CONFIRMED;
                            case ALREADY_LINKED -> ConfirmResult.ALREADY_LINKED;
                            case EXPIRED -> ConfirmResult.EXPIRED;
                            case CONFLICT -> ConfirmResult.CONFLICT;
                            case NOT_FOUND, UNAUTHORIZED, INVALID_STATE -> ConfirmResult.NOT_FOUND;
                        };
                        if (mapped == ConfirmResult.CONFIRMED || mapped == ConfirmResult.ALREADY_LINKED) {
                            return repository.findLinkByDiscord(discordUserId)
                                .thenApply(link -> {
                                    audit(AuditEvents.LINK_CONFIRMED, AuditEvent.SUCCESS, discordUserId,
                                        link.map(LinkAttemptRepository.PermanentLink::minecraftUuid).orElse(null),
                                        "DISCORD_SELF", discordUserId, "attemptId=" + attemptId);
                                    return mapped;
                                });
                        }
                        audit(AuditEvents.LINK_CONFIRMED, AuditEvent.REJECTED, discordUserId, null,
                            "DISCORD_SELF", discordUserId,
                            "attemptId=" + attemptId + ";outcome=" + mapped.name().toLowerCase(Locale.ROOT));
                        return CompletableFuture.completedFuture(mapped);
                    });
            });
    }

    private CompletableFuture<Boolean> verifyActiveMinecraftBeforeConfirm(
            String discordUserId, String detail) {
        return repository.findUnexpiredMinecraftUuidForConfirm(discordUserId, clock.instant())
            .thenCompose(mcUuidOpt -> verifyFoundMinecraftUuid(mcUuidOpt, discordUserId, detail));
    }

    private CompletableFuture<Boolean> verifyActiveMinecraftBeforeConfirmAttempt(
            String attemptId, String discordUserId, String detail) {
        return repository.findUnexpiredMinecraftUuidForConfirmAttempt(attemptId, discordUserId, clock.instant())
            .thenCompose(mcUuidOpt -> verifyFoundMinecraftUuid(mcUuidOpt, discordUserId, detail));
    }

    private CompletableFuture<Boolean> verifyFoundMinecraftUuid(
            Optional<String> mcUuidOpt, String discordUserId, String detail) {
        if (mcUuidOpt.isEmpty()) {
            return CompletableFuture.completedFuture(true);
        }
        String mcUuidRaw = mcUuidOpt.get();
        if (mcUuidRaw == null || mcUuidRaw.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        UUID mcUuid = UUID.fromString(mcUuidRaw);
        return safeVerifyAuth(mcUuid).thenCompose(auth -> {
            if (isStrictlyAuthenticated(auth, mcUuid)) {
                return CompletableFuture.completedFuture(true);
            }
            String stateLabel = authStateLabel(auth);
            audit(AuditEvents.LINK_CONFIRMED, AuditEvent.REJECTED, discordUserId,
                mcUuidRaw, "DISCORD_SELF", discordUserId,
                detail + ";minecraft-auth-" + stateLabel);
            return repository.cancelActiveForUuid(mcUuidRaw, clock.instant())
                .thenApply(ignored -> false);
        });
    }

    private CompletableFuture<PlayerAuthProvider.AuthResult> safeVerifyAuth(UUID minecraftUuid) {
        try {
            CompletableFuture<PlayerAuthProvider.AuthResult> future = authVerifier.verify(minecraftUuid);
            if (future == null) {
                return CompletableFuture.completedFuture(
                    PlayerAuthProvider.AuthResult.unknown("Authentication verifier returned null future."));
            }
            return future.handle((res, err) -> {
                if (err != null) {
                    LOGGER.log(Level.WARNING,
                        "Authentication verification failed for UUID " + minecraftUuid, err);
                    return PlayerAuthProvider.AuthResult.unknown("Authentication verifier threw an exception.");
                }
                return res != null
                    ? res
                    : PlayerAuthProvider.AuthResult.unknown("Authentication verifier returned null.");
            });
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING,
                "Authentication verification threw synchronously for UUID " + minecraftUuid, t);
            return CompletableFuture.completedFuture(
                PlayerAuthProvider.AuthResult.unknown("Authentication verifier threw an exception."));
        }
    }

    private static boolean isStrictlyAuthenticated(PlayerAuthProvider.AuthResult auth, UUID expectedUuid) {
        return auth != null
            && auth.state() == PlayerAuthProvider.AuthState.AUTHENTICATED
            && auth.authenticated()
            && auth.identityUuid() != null
            && !PlayerAuthProvider.isZeroUuid(auth.identityUuid())
            && auth.identityUuid().equals(expectedUuid);
    }

    private static String authStateLabel(PlayerAuthProvider.AuthResult auth) {
        return auth == null || auth.state() == null
            ? "unknown"
            : auth.state().name().toLowerCase(Locale.ROOT);
    }

    /** Cancels one specific attempt, only for its initiating Discord user. */
    public CompletableFuture<Boolean> cancelLinkingAttempt(
        String attemptId, String discordUserId) {
        if (attemptId == null || attemptId.isBlank()
            || !isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(false);
        }
        return repository.cancelAttemptForDiscord(attemptId, discordUserId, clock.instant())
            .thenApply(cancelled -> {
                if (cancelled) {
                    audit(AuditEvents.LINK_CANCELLED, AuditEvent.SUCCESS, discordUserId, null,
                        "DISCORD_SELF", discordUserId, "attemptId=" + attemptId);
                }
                return cancelled;
            });
    }

    public record LinkedAccount(
        String discordUserId, UUID minecraftUuid, String playerName, Instant linkedAt) {
    }

    /** Full linked-account details for status display, if linked. */
    public CompletableFuture<Optional<LinkedAccount>> linkedAccountByDiscord(String discordUserId) {
        if (!isValidDiscordSnowflake(discordUserId)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return repository.findLinkByDiscord(discordUserId)
            .thenCompose(link -> link.isEmpty()
                ? CompletableFuture.completedFuture(Optional.empty())
                : repository.findLinkedPlayerName(link.get().minecraftUuid())
                    .thenApply(name -> Optional.of(new LinkedAccount(
                        link.get().discordSnowflake(),
                        UUID.fromString(link.get().minecraftUuid()),
                        name.orElse(null),
                        link.get().linkedAt()))));
    }

    private void audit(
        String eventType, String result, String discordId, String minecraftUuid,
        String actorType, String actorId, String detail) {
        try {
            auditLogger.record(new AuditEvent(eventType, result, discordId, minecraftUuid,
                actorType, actorId, detail, clock.instant()));
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING,
                "Link audit sink failed [eventType=" + eventType + "]", failure);
        }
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
