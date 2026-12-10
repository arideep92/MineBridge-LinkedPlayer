package com.minebridge.linkedplayer.discord;

import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.linkedplayer.domain.LinkingService;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Registers and handles the {@code /link} Discord slash command tree
 * ({@code start}, {@code confirm}, {@code status}, {@code unlink}) via
 * MineBridge-Core's {@link SlashCommandRegistrar}.
 */
public final class DiscordLinkCommandRegistrar {
    private static final String COMMAND_NAME = "link";
    private static final String GENERIC_ERROR =
        "Unable to process your linking request right now. Please try again later.";

    private final LinkingService linkingService;
    private final Logger logger;
    private final BooleanSupplier activeCheck;

    public DiscordLinkCommandRegistrar(
        LinkingService linkingService,
        Logger logger,
        BooleanSupplier activeCheck) {
        this.linkingService = Objects.requireNonNull(linkingService, "linkingService");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.activeCheck = Objects.requireNonNull(activeCheck, "activeCheck");
    }

    public SlashCommandDefinition buildDefinition() {
        return SlashCommandDefinition.builder()
            .name(COMMAND_NAME)
            .description("Link or manage your Minecraft account")
            .scope(CommandScope.global())
            .subcommands(List.of(
                SubcommandDefinition.builder()
                    .name("start")
                    .description("Generate a private code to link your Minecraft account")
                    .handler(this::handleStart)
                    .build(),
                SubcommandDefinition.builder()
                    .name("confirm")
                    .description("Confirm your pending Minecraft account link")
                    .handler(this::handleConfirm)
                    .build(),
                SubcommandDefinition.builder()
                    .name("status")
                    .description("Check your current Minecraft account link status")
                    .handler(this::handleStatus)
                    .build(),
                SubcommandDefinition.builder()
                    .name("unlink")
                    .description("Unlink your Minecraft account or cancel an active request")
                    .handler(this::handleUnlink)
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

    CompletionStage<Void> handleStart(SlashCommandContext context) {
        return handleWithEphemeralDefer(context, discordId ->
            linkingService.startLinking(discordId).thenApply(result -> switch (result.status()) {
                case CREATED ->
                    "Your private linking code is: `" + result.rawCode() + "`\n"
                        + "In Minecraft, run `/linkedplayer redeem " + result.rawCode() + "`.\n"
                        + "Do not share this code. It expires <t:"
                        + result.expiresAt().getEpochSecond() + ":R>.";
                case CONFLICT ->
                    "You already have a linked Minecraft account or an active linking attempt. "
                        + "Use `/link status` or `/link unlink` first.";
                case RATE_LIMITED ->
                    "You are starting linking attempts too quickly. Please wait a moment and try again.";
                case INVALID_IDENTITY ->
                    "Your Discord account identity could not be verified.";
            }));
    }

    CompletionStage<Void> handleConfirm(SlashCommandContext context) {
        return handleWithEphemeralDefer(context, discordId ->
            linkingService.confirmLinking(discordId).thenApply(result -> switch (result) {
                case CONFIRMED ->
                    "Your Minecraft account is now permanently linked to your Discord account.";
                case ALREADY_LINKED ->
                    "Your Discord account is already linked to a Minecraft account.";
                case EXPIRED ->
                    "Your linking request has expired. Run `/link start` to begin a new one.";
                case CONFLICT ->
                    "This link cannot be confirmed because one of the accounts is already linked.";
                case NOT_FOUND, INVALID_IDENTITY ->
                    "No active linking request was found to confirm. Run `/link start` first.";
            }));
    }

    CompletionStage<Void> handleStatus(SlashCommandContext context) {
        return handleWithEphemeralDefer(context, discordId ->
            linkingService.statusByDiscord(discordId).thenApply(status -> switch (status.state()) {
                case LINKED ->
                    "Linked to Minecraft UUID `" + status.minecraftUuid() + "` since <t:"
                        + status.linkedAt().getEpochSecond() + ":F>.";
                case PENDING ->
                    "You have an active linking attempt in stage `" + status.pendingStage()
                        + "`.";
                case UNLINKED ->
                    "Your Discord account is not currently linked to any Minecraft account.";
                case INVALID_IDENTITY ->
                    "Your Discord account identity could not be verified.";
            }));
    }

    CompletionStage<Void> handleUnlink(SlashCommandContext context) {
        return handleWithEphemeralDefer(context, discordId ->
            linkingService.unlinkByDiscord(discordId).thenApply(outcome -> switch (outcome) {
                case UNLINKED ->
                    "Your Minecraft account has been unlinked from your Discord account.";
                case CANCELLED_ACTIVE_ONLY ->
                    "Your active linking request has been cancelled.";
                case NOT_LINKED ->
                    "You do not have a linked Minecraft account or an active linking request.";
                case INVALID_IDENTITY ->
                    "Your Discord account identity could not be verified.";
            }));
    }

    private CompletionStage<Void> handleWithEphemeralDefer(
        SlashCommandContext context,
        java.util.function.Function<String, CompletableFuture<String>> action) {
        InteractionResponder responder = context.getResponder();
        if (!activeCheck.getAsBoolean()) {
            return responder.reply(
                CommandReply.text("Account linking is currently unavailable."),
                ResponseVisibility.EPHEMERAL);
        }

        String discordId = Long.toString(context.getActor().user().id());
        return responder.deferReply(ResponseVisibility.EPHEMERAL)
            .thenCompose(ignored -> {
                if (!activeCheck.getAsBoolean()) {
                    return responder.editOriginal(
                        CommandReply.text("Account linking is shutting down. Please try again later."));
                }
                return action.apply(discordId)
                    .thenCompose(message -> responder.editOriginal(CommandReply.text(message)));
            })
            .exceptionallyCompose(failure -> {
                logger.log(Level.WARNING, "Discord /link command failed", failure);
                return responder.editOriginal(CommandReply.text(GENERIC_ERROR));
            });
    }
}
