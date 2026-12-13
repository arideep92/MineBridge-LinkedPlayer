package com.minebridge.linkedplayer.discord;

import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordPermissions;
import com.minebridge.api.command.InteractionContext;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.IntegrationType;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.command.TokenState;
import com.minebridge.api.component.ActionRow;
import com.minebridge.api.component.ButtonDefinition;
import com.minebridge.api.component.ButtonInteractionContext;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.component.ComponentResponder;
import com.minebridge.api.component.ComponentRouteMatch;
import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditEvents;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.storage.AuditLogRepository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Registers and handles the {@code /link} Discord slash command tree
 * ({@code help}, {@code status}, {@code code}, {@code confirm},
 * {@code unlink}, {@code logs}) and the Confirm/Cancel buttons shown after
 * a Minecraft code is entered.
 *
 * <p>Every interaction is acknowledged through Core's responder lifecycle
 * (ephemeral defer for slash commands, {@code deferEdit} for buttons)
 * before any asynchronous work. Button handlers never trust the component
 * label: the attempt is bound to the Discord initiator at code-entry time
 * and confirmation/cancellation re-verify the acting Discord user ID in the
 * repository transaction.
 */
public final class DiscordLinkCommandRegistrar {
    private static final String COMMAND_NAME = "link";
    public static final String CONFIRM_PREFIX = "link-confirm:";
    public static final String CANCEL_PREFIX = "link-cancel:";
    private static final String GENERIC_ERROR =
        "Unable to process your linking request right now. Please try again later.";
    private static final int LOG_PAGE_SIZE = 10;

    private final LinkingService linkingService;
    private final RoleSyncService roleSyncService;
    private final boolean banSyncEnabled;
    private final BooleanSupplier banSyncActiveCheck;
    private final AuditLogRepository auditLogRepository;
    private final AuditLogger auditLogger;
    private final Logger logger;
    private final BooleanSupplier activeCheck;

    public DiscordLinkCommandRegistrar(
        LinkingService linkingService,
        RoleSyncService roleSyncService,
        AuditLogRepository auditLogRepository,
        AuditLogger auditLogger,
        Logger logger,
        BooleanSupplier activeCheck) {
        this(linkingService, roleSyncService, false, () -> false, auditLogRepository, auditLogger,
            logger, activeCheck);
    }

    public DiscordLinkCommandRegistrar(
        LinkingService linkingService,
        RoleSyncService roleSyncService,
        boolean banSyncEnabled,
        AuditLogRepository auditLogRepository,
        AuditLogger auditLogger,
        Logger logger,
        BooleanSupplier activeCheck) {
        this(linkingService, roleSyncService, banSyncEnabled, () -> false, auditLogRepository,
            auditLogger, logger, activeCheck);
    }

    public DiscordLinkCommandRegistrar(
        LinkingService linkingService,
        RoleSyncService roleSyncService,
        boolean banSyncEnabled,
        BooleanSupplier banSyncActiveCheck,
        AuditLogRepository auditLogRepository,
        AuditLogger auditLogger,
        Logger logger,
        BooleanSupplier activeCheck) {
        this.linkingService = Objects.requireNonNull(linkingService, "linkingService");
        this.roleSyncService = Objects.requireNonNull(roleSyncService, "roleSyncService");
        this.banSyncEnabled = banSyncEnabled;
        this.banSyncActiveCheck = Objects.requireNonNull(banSyncActiveCheck, "banSyncActiveCheck");
        this.auditLogRepository = auditLogRepository; // nullable: compat constructor
        this.auditLogger = Objects.requireNonNull(auditLogger, "auditLogger");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.activeCheck = Objects.requireNonNull(activeCheck, "activeCheck");
    }

    /** Compatibility constructor without role sync or audit persistence. */
    public DiscordLinkCommandRegistrar(
        LinkingService linkingService,
        Logger logger,
        BooleanSupplier activeCheck) {
        this(linkingService,
            new RoleSyncService(false, 0, 0, false, 0, 0,
                new UnavailableDiscordRoleGateway(), AuditLogger.NOOP,
                java.time.Clock.systemUTC(),
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> Thread.ofPlatform().daemon(true).name("linkedplayer-roles-compat").unstarted(r))),
            null,
            AuditLogger.NOOP,
            logger,
            activeCheck);
    }

    public SlashCommandDefinition buildDefinition() {
        return SlashCommandDefinition.builder()
            .name(COMMAND_NAME)
            .description("Link your Minecraft account (start in Minecraft with /linkedplayer link)")
            .scope(CommandScope.global())
            .integrationTypes(List.of(IntegrationType.GUILD_INSTALL, IntegrationType.USER_INSTALL))
            .contexts(List.of(InteractionContext.GUILD, InteractionContext.BOT_DM,
                InteractionContext.PRIVATE_CHANNEL))
            .subcommands(List.of(
                SubcommandDefinition.builder()
                    .name("help")
                    .description("Show linking help")
                    .handler(this::handleHelp)
                    .build(),
                SubcommandDefinition.builder()
                    .name("status")
                    .description("Show your Minecraft link status")
                    .handler(this::handleStatus)
                    .build(),
                SubcommandDefinition.builder()
                    .name("code")
                    .description("Enter the 6-digit code from Minecraft (/linkedplayer link)")
                    .options(List.of(CommandOption.builder()
                        .type(CommandOptionType.STRING)
                        .name("code")
                        .description("Six-digit code shown in Minecraft")
                        .required(true)
                        .minLength(6)
                        .maxLength(9)
                        .build()))
                    .handler(this::handleCode)
                    .build(),
                SubcommandDefinition.builder()
                    .name("confirm")
                    .description("Confirm a pending link after entering a code")
                    .handler(this::handleConfirm)
                    .build(),
                SubcommandDefinition.builder()
                    .name("unlink")
                    .description("Unlink your Minecraft account or cancel a pending link")
                    .handler(this::handleUnlink)
                    .build(),
                SubcommandDefinition.builder()
                    .name("logs")
                    .description("Admin-only: recent connection audit log")
                    .options(List.of(CommandOption.builder()
                        .type(CommandOptionType.INTEGER)
                        .name("page")
                        .description("Page number (default 1)")
                        .required(false)
                        .minIntegerValue(1)
                        .build()))
                    .handler(this::handleLogs)
                    .build()
            ))
            .build();
    }

    public void register(SlashCommandRegistrar registrar) {
        Objects.requireNonNull(registrar, "registrar");
        registrar.register(buildDefinition());
    }

    public void unregister(SlashCommandRegistrar registrar) {
        if (registrar != null) {
            registrar.unregister(COMMAND_NAME, CommandScope.global());
        }
    }

    public void registerComponents(ComponentRegistrar registrar) {
        Objects.requireNonNull(registrar, "registrar");
        registrar.registerButton(CONFIRM_PREFIX, ComponentRouteMatch.PREFIX, this::handleConfirmButton);
        registrar.registerButton(CANCEL_PREFIX, ComponentRouteMatch.PREFIX, this::handleCancelButton);
    }

    public void unregisterComponents(ComponentRegistrar registrar) {
        if (registrar != null) {
            registrar.unregisterButton(CONFIRM_PREFIX, ComponentRouteMatch.PREFIX);
            registrar.unregisterButton(CANCEL_PREFIX, ComponentRouteMatch.PREFIX);
        }
    }

    // --- Slash handlers ---

    private CompletionStage<Void> handleHelp(SlashCommandContext context) {
        return handleEphemeral(context, (discordId, username) ->
            CompletableFuture.completedFuture(new Reply("""
                **MineBridge — Account Linking**
                1. In Minecraft, run `/linkedplayer link` to get a private 6-digit code.
                2. Send the code to this bot: `/link code <code>` (here in DM works best).
                3. Press **Confirm** to link your accounts.

                `/link status` — check your link
                `/link unlink` — remove the link
                Codes expire in 5 minutes. Never share your code with anyone else.\
                """, List.of())));
    }

    private CompletionStage<Void> handleStatus(SlashCommandContext context) {
        return handleEphemeral(context, (discordId, username) ->
            linkingService.linkedAccountByDiscord(discordId)
                .thenCompose(account -> {
                    if (account.isPresent()) {
                        LinkingService.LinkedAccount linked = account.get();
                        return roleSyncStatusLine(discordId).thenApply(roleLine ->
                            new Reply("**MineBridge — Link Status**\n"
                                + "Status: Linked\n"
                                + "Minecraft username: " + safeName(linked.playerName()) + "\n"
                                + "Minecraft UUID: `" + linked.minecraftUuid() + "`\n"
                                + "Discord: @" + safeName(username) + "\n"
                                + "Linked: <t:" + linked.linkedAt().getEpochSecond() + ":F>\n"
                                + roleLine, List.of()));
                    }
                    return linkingService.statusByDiscord(discordId).thenApply(status -> {
                        if (status.state() == LinkingService.LinkState.PENDING) {
                            return new Reply("**MineBridge — Link Status**\n"
                                + "Status: Linking in progress\n\n"
                                + "Finish in Discord with `/link code <code>` and press Confirm, "
                                + "or run `/link unlink` to cancel.", List.of());
                        }
                        return new Reply("**MineBridge — Link Status**\n"
                            + "Status: Not linked\n\n"
                            + "To link your accounts:\n"
                            + "1. In Minecraft, run `/linkedplayer link`\n"
                            + "2. Send the 6-digit code here with `/link code <code>`\n"
                            + "3. Press **Confirm**", List.of());
                    });
                }));
    }

    private CompletionStage<Void> handleCode(SlashCommandContext context) {
        return handleEphemeral(context, (discordId, username) -> {
            Optional<String> code;
            try {
                code = context.getStringOption("code");
            } catch (IllegalArgumentException wrongType) {
                code = Optional.empty();
            }
            if (code.isEmpty()) {
                return CompletableFuture.completedFuture(new Reply(
                    "Usage: `/link code <6-digit code>` — run `/linkedplayer link` in Minecraft first.",
                    List.of()));
            }
            return linkingService.enterCodeFromDiscord(code.get(), discordId)
                .thenApply(outcome -> switch (outcome.result()) {
                    case ENTERED -> new Reply(
                        "Verification successful!\n"
                            + "Minecraft account: " + safeName(outcome.playerName()) + "\n"
                            + "Discord account: @" + safeName(username) + "\n\n"
                            + "Confirm linking to connect these accounts."
                            + (outcome.confirmationExpiresAt() != null
                                ? " Expires <t:" + outcome.confirmationExpiresAt().getEpochSecond() + ":R>."
                                : ""),
                        List.of(ActionRow.of(
                            ButtonDefinition.success(CONFIRM_PREFIX + outcome.attemptId(), "Confirm link"),
                            ButtonDefinition.danger(CANCEL_PREFIX + outcome.attemptId(), "Cancel"))));
                    case RATE_LIMITED -> new Reply(
                        "Too many code attempts. Wait a moment, then try again — "
                            + "in Minecraft run `/linkedplayer link` for a fresh code if yours expired.",
                        List.of());
                    case ALREADY_LINKED -> new Reply(
                        "Your Discord account is already linked. Use `/link status` to see your accounts "
                            + "or `/link unlink` first.", List.of());
                    case CONFLICT -> new Reply(
                        "This code can no longer be used because one of the accounts already has a link "
                            + "or a pending request. Run `/linkedplayer link` in Minecraft for a fresh code.",
                        List.of());
                    case TOO_MANY_FAILURES -> new Reply(
                        "This code has been cancelled after too many failed entries. "
                            + "In Minecraft, run `/linkedplayer link` for a new code.", List.of());
                    case INVALID_IDENTITY -> new Reply(
                        "Your Discord account identity could not be verified.", List.of());
                    case INVALID_OR_UNAVAILABLE -> new Reply(
                        "That code is invalid, expired, or unavailable. "
                            + "In Minecraft, run `/linkedplayer link` and enter the new 6-digit code here.",
                        List.of());
                });
        });
    }

    private CompletionStage<Void> handleConfirm(SlashCommandContext context) {
        return handleEphemeral(context, (discordId, username) ->
            linkingService.confirmLinking(discordId)
                .thenCompose(result -> switch (result) {
                    case CONFIRMED, ALREADY_LINKED ->
                        afterConfirmed(discordId, "Your Minecraft account is now linked to your Discord account.");
                    case EXPIRED -> CompletableFuture.completedFuture(new Reply(
                        "Your linking request expired. In Minecraft run `/linkedplayer link`, "
                            + "then `/link code <code>` here.", List.of()));
                    case CONFLICT -> CompletableFuture.completedFuture(new Reply(
                        "This link cannot be confirmed because one of the accounts is already linked "
                            + "to another account.", List.of()));
                    case NOT_FOUND, INVALID_IDENTITY -> CompletableFuture.completedFuture(new Reply(
                        "No pending link to confirm. In Minecraft run `/linkedplayer link`, "
                            + "then enter the code here with `/link code <code>`.", List.of()));
                }));
    }

    private CompletionStage<Void> handleUnlink(SlashCommandContext context) {
        return handleEphemeral(context, (discordId, username) ->
            linkingService.linkedAccountByDiscord(discordId)
                .thenCompose(prior -> linkingService.unlinkByDiscord(discordId)
                    .thenCompose(outcome -> switch (outcome) {
                        case UNLINKED -> {
                            String uuid = prior.map(a -> a.minecraftUuid().toString()).orElse(null);
                            yield roleSyncService.removeOnUnlink(discordId, uuid)
                                .thenApply(role -> new Reply(
                                    "Your Minecraft account has been unlinked from your Discord account."
                                        + roleOutcomeSuffix(role, false), List.of()));
                        }
                        case CANCELLED_ACTIVE_ONLY -> CompletableFuture.completedFuture(new Reply(
                            "Your pending linking request has been cancelled.", List.of()));
                        case NOT_LINKED -> CompletableFuture.completedFuture(new Reply(
                            "You do not have a linked Minecraft account or a pending linking request.",
                            List.of()));
                        case INVALID_IDENTITY -> CompletableFuture.completedFuture(new Reply(
                            "Your Discord account identity could not be verified.", List.of()));
                    })));
    }

    private CompletionStage<Void> handleLogs(SlashCommandContext context) {
        return handleEphemeral(context, (discordId, username) -> {
            if (!isAdmin(context)) {
                auditAdmin(discordId, AuditEvent.DENIED, "logs-access-denied");
                return CompletableFuture.completedFuture(new Reply(
                    "You need the Administrator permission in this server to view connection logs.",
                    List.of()));
            }
            if (auditLogRepository == null) {
                return CompletableFuture.completedFuture(new Reply(
                    "Audit log is unavailable.", List.of()));
            }
            long page = 1;
            try {
                page = context.getIntegerOption("page").orElse(1L);
            } catch (IllegalArgumentException wrongType) {
                page = 1;
            }
            if (page < 1) {
                page = 1;
            }
            final long safePage = page;
            int offset = (int) Math.min(Integer.MAX_VALUE, (safePage - 1) * LOG_PAGE_SIZE);
            return auditLogRepository.listRecent(LOG_PAGE_SIZE + 1, offset)
                .thenApply(entries -> {
                    auditAdmin(discordId, AuditEvent.SUCCESS, "logs-viewed page=" + safePage);
                    if (entries.isEmpty()) {
                        return new Reply("**Connection logs** (page " + safePage + ")\nNo events recorded.",
                            List.of());
                    }
                    boolean hasNext = entries.size() > LOG_PAGE_SIZE;
                    StringBuilder sb = new StringBuilder("**Connection logs** (page " + safePage + ")");
                    for (AuditLogRepository.AuditEntry entry :
                        entries.subList(0, Math.min(LOG_PAGE_SIZE, entries.size()))) {
                        sb.append("\n<t:").append(entry.createdAt().getEpochSecond()).append(":R> **")
                            .append(entry.eventType()).append("** ").append(entry.result());
                        if (entry.discordId() != null) {
                            sb.append(" discord=`").append(entry.discordId()).append('`');
                        }
                        if (entry.minecraftUuid() != null) {
                            sb.append(" mc=`").append(entry.minecraftUuid()).append('`');
                        }
                        if (entry.detail() != null && !entry.detail().isBlank()) {
                            sb.append(" — ").append(entry.detail());
                        }
                    }
                    sb.append(hasNext
                        ? "\nPage " + safePage + " — use `/link logs page:" + (safePage + 1) + "` for older events."
                        : "\nPage " + safePage + " (last page)");
                    String text = sb.toString();
                    return new Reply(text.length() > 2000 ? text.substring(0, 2000) : text, List.of());
                });
        });
    }

    // --- Button handlers ---

    private CompletionStage<Void> handleConfirmButton(ButtonInteractionContext context) {
        return handleButton(context, CONFIRM_PREFIX, (attemptId, discordId) ->
            linkingService.confirmLinkingAttempt(attemptId, discordId)
                .thenCompose(result -> switch (result) {
                    case CONFIRMED, ALREADY_LINKED ->
                        afterConfirmed(discordId, "Your Minecraft account is now linked to your Discord account.");
                    case EXPIRED -> CompletableFuture.completedFuture(new Reply(
                        "This linking request has expired. In Minecraft run `/linkedplayer link` for a new code.",
                        List.of()));
                    case CONFLICT -> CompletableFuture.completedFuture(new Reply(
                        "This link cannot be confirmed because one of the accounts is already linked "
                            + "to another account.", List.of()));
                    case NOT_FOUND, INVALID_IDENTITY -> CompletableFuture.completedFuture(new Reply(
                        "This confirmation is invalid, expired, or belongs to another account.", List.of()));
                }));
    }

    private CompletionStage<Void> handleCancelButton(ButtonInteractionContext context) {
        return handleButton(context, CANCEL_PREFIX, (attemptId, discordId) ->
            linkingService.cancelLinkingAttempt(attemptId, discordId)
                .thenApply(cancelled -> new Reply(cancelled
                    ? "Linking cancelled. No accounts were connected."
                    : "This cancellation is invalid, expired, or belongs to another account.",
                    List.of())));
    }

    private CompletionStage<Void> handleButton(
        ButtonInteractionContext context,
        String prefix,
        java.util.function.BiFunction<String, String, CompletableFuture<Reply>> action) {
        ComponentResponder responder = context.getResponder();
        if (!canStartInitialAck(responder, "button")) {
            return CompletableFuture.completedFuture(null);
        }
        CompletionStage<Void> acknowledgement;
        try {
            acknowledgement = responder.deferEdit();
        } catch (IllegalStateException alreadyAcknowledged) {
            logger.log(Level.FINE, "Discord button initial acknowledgement was already claimed");
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            logUnexpected("button initial acknowledgement invocation failed", failure);
            return CompletableFuture.failedFuture(failure);
        }
        return acknowledgement.handle((ignored, failure) -> failure)
            .thenCompose(failure -> failure == null
                ? continueButton(context, responder, prefix, action)
                : recoverInitialAckFailure(responder, "button", failure));
    }

    private CompletionStage<Void> continueButton(
        ButtonInteractionContext context,
        ComponentResponder responder,
        String prefix,
        java.util.function.BiFunction<String, String, CompletableFuture<Reply>> action) {
        String discordId;
        try {
            discordId = Long.toString(context.getActor().user().id());
        } catch (RuntimeException actorFailure) {
            logUnexpected("Could not resolve Discord button actor", actorFailure);
            return editAfterOperationFailure(responder, "button", null, actorFailure);
        }
        String componentId = context.getComponentId();
        String attemptId = componentId != null && componentId.startsWith(prefix)
            ? componentId.substring(prefix.length()) : null;
        if (attemptId == null || !isUuid(attemptId)) {
            return editReply(responder, "button", discordId, new Reply(
                "This button is no longer valid. Start again with `/linkedplayer link` in Minecraft.",
                List.of()));
        }
        if (!activeCheck.getAsBoolean()) {
            return editReply(responder, "button", discordId, new Reply(
                "Account linking is currently unavailable.", List.of()));
        }
        CompletableFuture<Reply> operation;
        try {
            operation = action.apply(attemptId, discordId);
        } catch (RuntimeException failure) {
            return editAfterOperationFailure(responder, "button", discordId, failure);
        }
        return operation.handle((reply, failure) -> failure == null
                ? editReply(responder, "button", discordId, reply)
                : editAfterOperationFailure(responder, "button", discordId, failure))
            .thenCompose(stage -> stage);
    }

    // --- Shared helpers ---

    private CompletableFuture<Reply> afterConfirmed(String discordId, String baseMessage) {
        return linkingService.linkedAccountByDiscord(discordId)
            .thenCompose(account -> {
                String uuid = account.map(a -> a.minecraftUuid().toString()).orElse(null);
                return roleSyncService.grantOnLink(discordId, uuid)
                    .thenApply(role -> new Reply(
                        baseMessage + roleOutcomeSuffix(role, true), List.of()));
            });
    }

    private String roleOutcomeSuffix(RoleSyncService.RoleSyncResult role, boolean grant) {
        if (role == null) {
            return "";
        }
        return switch (role.status()) {
            case GRANTED -> "\nDiscord role: granted.";
            case REMOVED -> "\nDiscord role: removed.";
            case SKIPPED_DISABLED -> "";
            case UNAVAILABLE -> "\nDiscord role sync: unavailable right now "
                + "(Core disconnected or capability missing) — your link is still active.";
            case FAILED -> "\nDiscord role sync failed — your link is still active; "
                + "an administrator can review `/link logs`.";
        };
    }

    private CompletableFuture<String> roleSyncStatusLine(String discordId) {
        CompletableFuture<String> roleFuture;
        if (!roleSyncService.isEnabled()) {
            roleFuture = CompletableFuture.completedFuture("Role sync: Not enabled");
        } else if (auditLogRepository == null) {
            roleFuture = CompletableFuture.completedFuture("Role sync: Unknown");
        } else {
            roleFuture = auditLogRepository.findLatestRoleSync(discordId)
                .thenApply(latest -> latest.map(entry -> switch (entry.result()) {
                    case AuditEvent.SUCCESS -> entry.detail() != null
                        && entry.detail().startsWith("remove:")
                        ? "Role sync: Removed" : "Role sync: Granted";
                    case AuditEvent.UNAVAILABLE -> "Role sync: Unavailable (Core disconnected or capability missing)";
                    case AuditEvent.FAILED -> "Role sync: Failed (see /link logs)";
                    default -> "Role sync: " + entry.result();
                }).orElse("Role sync: Pending"));
        }
        return roleFuture.thenApply(roleLine -> {
            if (!banSyncEnabled) {
                return roleLine;
            }
            return banSyncActiveCheck.getAsBoolean()
                ? roleLine + "\nBan sync: Active"
                : roleLine + "\nBan sync: Unavailable (Core guild-moderation events missing)";
        });
    }

    private CompletionStage<Void> handleEphemeral(
        SlashCommandContext context,
        java.util.function.BiFunction<String, String, CompletableFuture<Reply>> action) {
        InteractionResponder responder = context.getResponder();
        if (!canStartInitialAck(responder, "/link")) {
            return CompletableFuture.completedFuture(null);
        }
        CompletionStage<Void> acknowledgement;
        try {
            acknowledgement = responder.deferReply(ResponseVisibility.EPHEMERAL);
        } catch (IllegalStateException alreadyAcknowledged) {
            logger.log(Level.FINE, "Discord slash initial acknowledgement was already claimed");
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException failure) {
            logUnexpected("Discord /link initial acknowledgement invocation failed", failure);
            return CompletableFuture.failedFuture(failure);
        }
        return acknowledgement.handle((ignored, failure) -> failure)
            .thenCompose(failure -> failure == null
                ? continueSlash(context, responder, action)
                : recoverInitialAckFailure(responder, "/link", failure));
    }

    private CompletionStage<Void> continueSlash(
        SlashCommandContext context,
        InteractionResponder responder,
        java.util.function.BiFunction<String, String, CompletableFuture<Reply>> action) {
        if (!activeCheck.getAsBoolean()) {
            return editReply(responder, "/link", null,
                new Reply("Account linking is shutting down. Please try again later.", List.of()));
        }
        String discordId;
        String username;
        try {
            discordId = Long.toString(context.getActor().user().id());
            username = context.getActor().user().username();
        } catch (RuntimeException actorFailure) {
            logUnexpected("Could not resolve Discord slash actor", actorFailure);
            return editAfterOperationFailure(responder, "/link", null, actorFailure);
        }
        CompletableFuture<Reply> operation;
        try {
            operation = action.apply(discordId, username);
        } catch (RuntimeException failure) {
            return editAfterOperationFailure(responder, "/link", discordId, failure);
        }
        return operation.handle((reply, failure) -> failure == null
                ? editReply(responder, "/link", discordId, reply)
                : editAfterOperationFailure(responder, "/link", discordId, failure))
            .thenCompose(stage -> stage);
    }

    private boolean canStartInitialAck(InteractionResponder responder, String operation) {
        AcknowledgementState state = responder.getAcknowledgementState();
        AckDeadlineState deadline = responder.getAckDeadlineState();
        TokenState token = responder.getTokenState();
        if (token == TokenState.DISCORD_EXPIRED || token == TokenState.LOCALLY_EXPIRED) {
            logger.warning("Discord interaction is expired; initial acknowledgement not attempted"
                + " [operation=" + operation + ", tokenState=" + token + "]");
            return false;
        }
        if (deadline != AckDeadlineState.WITHIN_DEADLINE) {
            logger.warning("Discord initial acknowledgement deadline elapsed; no response attempted"
                + " [operation=" + operation + ", deadlineState=" + deadline + "]");
            return false;
        }
        if (state == AcknowledgementState.PENDING && token == TokenState.BEFORE_ACK) {
            return true;
        }
        if (state != AcknowledgementState.PENDING) {
            logger.log(Level.FINE,
                "Discord interaction is not pending; duplicate initial acknowledgement avoided"
                    + " [operation=" + operation + ", acknowledgementState=" + state + "]");
        } else {
            logger.warning("Discord interaction token is not available for initial acknowledgement"
                + " [operation=" + operation + ", tokenState=" + token + "]");
        }
        return false;
    }

    private CompletionStage<Void> recoverInitialAckFailure(
        InteractionResponder responder, String operation, Throwable failure) {
        Throwable cause = unwrap(failure);
        InteractionFailureReason reason = deliveryFailureReason(cause);
        logDeliveryFailure(operation, null, reason, cause);
        if (reason == InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE
            && responder.getAcknowledgementState() == AcknowledgementState.UNCERTAIN
            && responder.getTokenState() != TokenState.DISCORD_EXPIRED
            && responder.getTokenState() != TokenState.LOCALLY_EXPIRED) {
            return editReply(responder, operation, null,
                new Reply(GENERIC_ERROR, List.of()));
        }
        return CompletableFuture.failedFuture(cause);
    }

    private CompletionStage<Void> editAfterOperationFailure(
        InteractionResponder responder, String operation, String discordId, Throwable failure) {
        Throwable cause = unwrap(failure);
        logger.log(Level.WARNING,
            "Discord interaction operation failed [operation=" + operation
                + ", actorId=" + safeLogId(discordId) + "]", cause);
        return editReply(responder, operation, discordId, new Reply(GENERIC_ERROR, List.of()));
    }

    private CompletionStage<Void> editReply(
        InteractionResponder responder, String operation, String discordId, Reply reply) {
        try {
            return responder.editOriginal(toReply(reply)).whenComplete((ignored, failure) -> {
                if (failure != null) {
                    Throwable cause = unwrap(failure);
                    logDeliveryFailure(operation, discordId,
                        deliveryFailureReason(cause), cause);
                }
            });
        } catch (RuntimeException failure) {
            Throwable cause = unwrap(failure);
            logDeliveryFailure(operation, discordId, deliveryFailureReason(cause), cause);
            return CompletableFuture.failedFuture(cause);
        }
    }

    private void logDeliveryFailure(
        String operation,
        String discordId,
        InteractionFailureReason reason,
        Throwable failure) {
        String message = "Discord interaction delivery failed [operation=" + operation
            + ", actorId=" + safeLogId(discordId) + ", classification=" + reason + "]";
        if (reason == InteractionFailureReason.INTERACTION_EXPIRED) {
            logger.warning(message);
        } else {
            logger.log(Level.WARNING, message, failure);
        }
    }

    private void logUnexpected(String message, Throwable failure) {
        logger.log(Level.SEVERE, message, failure);
    }

    private static String safeLogId(String discordId) {
        return discordId == null ? "unknown" : discordId;
    }

    private static InteractionFailureReason deliveryFailureReason(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InteractionDeliveryException deliveryFailure) {
                return deliveryFailure.getReason();
            }
        }
        return InteractionFailureReason.CORE_INTERNAL_ERROR;
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
            && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /**
     * Centralized, fail-closed admin check for {@code /link logs}: the actor
     * must be a guild member whose interaction permissions include
     * ADMINISTRATOR or MANAGE_GUILD. DMs (no member), missing permission
     * snapshots, and any unexpected failure are all denied. UI visibility
     * is never treated as authorization.
     */
    private static boolean isAdmin(SlashCommandContext context) {
        try {
            var member = context.getActor().member();
            if (member.isEmpty()) {
                return false;
            }
            var permissions = member.get().permissions();
            if (permissions.isEmpty()) {
                return false;
            }
            return permissions.get().has(DiscordPermissions.ADMINISTRATOR)
                || permissions.get().has(DiscordPermissions.MANAGE_GUILD);
        } catch (RuntimeException checkFailure) {
            return false;
        }
    }

    private void auditAdmin(String discordId, String result, String detail) {
        try {
            auditLogger.record(new AuditEvent(AuditEvents.ADMIN_ACTION, result, discordId, null,
                "DISCORD_SELF", discordId, detail, Instant.now()));
        } catch (RuntimeException failure) {
            logger.log(Level.WARNING,
                "Discord admin audit sink failed [eventType=" + AuditEvents.ADMIN_ACTION + "]",
                failure);
        }
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String safeName(String name) {
        if (name == null || name.isBlank()) {
            return "Unknown";
        }
        return name.replaceAll("[`*_~<>\\[\\]|\\\\]", "").trim();
    }

    private static CommandReply toReply(Reply reply) {
        CommandReply.Builder builder = CommandReply.builder().content(reply.text());
        if (reply.rows() != null && !reply.rows().isEmpty()) {
            builder.components(reply.rows());
        }
        return builder.build();
    }

    private record Reply(String text, List<ActionRow> rows) {
    }
}
