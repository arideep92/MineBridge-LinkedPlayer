package com.minebridge.linkedplayer.discord;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordMember;
import com.minebridge.api.command.DiscordPermissions;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.command.TokenState;
import com.minebridge.api.component.ButtonDefinition;
import com.minebridge.api.component.ButtonInteractionContext;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.component.ComponentResponder;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.AuditLogRepository;
import com.minebridge.linkedplayer.storage.DatabaseAuditLogger;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Slash/button interaction tests using Core API test doubles. No real
 * Discord integration is performed.
 */
class DiscordLinkCommandRegistrarTest {
    private static final long DISCORD_USER_ID = 100000000000000555L;
    private static final long OTHER_USER_ID = 100000000000000556L;
    private static final long GUILD_ID = 100000000000000777L;

    @TempDir
    Path tempDir;

    private record Fixture(
        DatabaseManager db,
        LinkingService service,
        AuditLogRepository auditRepo,
        DiscordLinkCommandRegistrar registrar,
        SlashCommandDefinition definition) {
    }

    private Fixture newFixture(String name) throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve(name + ".db"));
        db.initialize();
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve(name + ".key")).secret());
        Clock clock = Clock.systemUTC();
        AuditLogRepository auditRepo = new AuditLogRepository(db);
        LinkingService service = new LinkingService(
            new LinkAttemptRepository(db), hmac, new LinkingCodeGenerator(), clock,
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            Duration.ofMinutes(5), Duration.ofMinutes(5),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            5, 3, new DatabaseAuditLogger(auditRepo, Logger.getLogger("test")));
        RoleSyncService roleSync = new RoleSyncService(
            false, 0, 0, true, 0, 0, new UnavailableDiscordRoleGateway(),
            new DatabaseAuditLogger(auditRepo, Logger.getLogger("test")), clock,
            Executors.newSingleThreadScheduledExecutor());
        DiscordLinkCommandRegistrar registrar = new DiscordLinkCommandRegistrar(
            service, roleSync, auditRepo,
            new DatabaseAuditLogger(auditRepo, Logger.getLogger("test")),
            Logger.getLogger("test"), () -> true);
        return new Fixture(db, service, auditRepo, registrar, registrar.buildDefinition());
    }

    @Test
    void minecraftFirstCodeEntryButtonsAuthorizeActorEndToEnd() throws Exception {
        Fixture f = newFixture("discord-e2e");
        try (DatabaseManager db = f.db()) {
            SlashCommandRegistrar coreRegistrar = mock(SlashCommandRegistrar.class);
            f.registrar().register(coreRegistrar);
            assertEquals(6, f.definition().getSubcommands().size());

            UUID mcUuid = UUID.randomUUID();
            LinkingService.StartLinkResult started =
                f.service().startLinkingFromMinecraft(mcUuid, "Steve").get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());

            // /link code <code> in DM
            InteractionResponder responder = mockResponder();
            SlashCommandContext ctx = mockContext(DISCORD_USER_ID, responder);
            when(ctx.getStringOption("code")).thenReturn(Optional.of(started.rawCode()));
            findSubcommand(f.definition(), "code").getHandler().handle(ctx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(responder).deferReply(ResponseVisibility.EPHEMERAL);
            CommandReply codeReply = captureEdit(responder);
            assertTrue(codeReply.getContent().contains("Verification successful!"));
            assertTrue(codeReply.getContent().contains("Steve"));
            assertEquals(1, codeReply.getComponents().size());
            List<ButtonDefinition> buttons = codeReply.getComponents().get(0).getComponents().stream()
                .map(c -> (ButtonDefinition) c).toList();
            assertEquals(2, buttons.size());
            String confirmId = buttons.get(0).getLocalId().orElseThrow();
            String cancelId = buttons.get(1).getLocalId().orElseThrow();
            assertTrue(confirmId.startsWith(DiscordLinkCommandRegistrar.CONFIRM_PREFIX));
            assertTrue(cancelId.startsWith(DiscordLinkCommandRegistrar.CANCEL_PREFIX));
            assertEquals(confirmId.substring(DiscordLinkCommandRegistrar.CONFIRM_PREFIX.length()),
                cancelId.substring(DiscordLinkCommandRegistrar.CANCEL_PREFIX.length()));

            // Wrong actor presses Confirm: rejected, still unlinked.
            ComponentResponder wrongResponder = mockComponentResponder();
            pressButton(f, confirmId, OTHER_USER_ID, wrongResponder);
            assertTrue(captureComponentEdit(wrongResponder).getContent()
                .contains("belongs to another account"));
            assertEquals(LinkingService.LinkState.PENDING,
                f.service().statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS).state());

            // Correct actor presses Confirm: linked. Role sync disabled here.
            ComponentResponder okResponder = mockComponentResponder();
            pressButton(f, confirmId, DISCORD_USER_ID, okResponder);
            assertTrue(captureComponentEdit(okResponder).getContent().contains("now linked"));
            assertEquals(LinkingService.LinkState.LINKED,
                f.service().statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS).state());

            // Replay of the same button: idempotent already-linked path, no error.
            ComponentResponder replayResponder = mockComponentResponder();
            pressButton(f, confirmId, DISCORD_USER_ID, replayResponder);
            assertTrue(captureComponentEdit(replayResponder).getContent().contains("now linked"));

            // /link status shows linked details incl. role sync state.
            InteractionResponder statusResponder = mockResponder();
            findSubcommand(f.definition(), "status").getHandler()
                .handle(mockContext(DISCORD_USER_ID, statusResponder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            String statusText = captureEdit(statusResponder).getContent();
            assertTrue(statusText.contains("Status: Linked"));
            assertTrue(statusText.contains("Steve"));
            assertTrue(statusText.contains(mcUuid.toString()));
            assertTrue(statusText.contains("Role sync: Not enabled"));

            // Audit log contains the flow and never the raw code.
            List<AuditLogRepository.AuditEntry> entries =
                f.auditRepo().listRecent(50, 0).get(5, TimeUnit.SECONDS);
            assertTrue(entries.stream().anyMatch(e -> e.eventType().equals("LINK_STARTED")));
            assertTrue(entries.stream().anyMatch(e -> e.eventType().equals("CODE_ACCEPTED")));
            assertTrue(entries.stream().anyMatch(e -> e.eventType().equals("LINK_CONFIRMED")));
            assertTrue(entries.stream().noneMatch(e -> started.rawCode().equals(e.detail())));

            // /link unlink
            InteractionResponder unlinkResponder = mockResponder();
            findSubcommand(f.definition(), "unlink").getHandler()
                .handle(mockContext(DISCORD_USER_ID, unlinkResponder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(captureEdit(unlinkResponder).getContent().contains("unlinked"));
            assertEquals(LinkingService.LinkState.UNLINKED,
                f.service().statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS).state());
        }
    }

    @Test
    void cancelButtonOnlyWorksForInitiatingActor() throws Exception {
        Fixture f = newFixture("discord-cancel");
        try (DatabaseManager db = f.db()) {
            UUID mcUuid = UUID.randomUUID();
            LinkingService.StartLinkResult started =
                f.service().startLinkingFromMinecraft(mcUuid, "Alex").get(5, TimeUnit.SECONDS);
            var entered = f.service().enterCodeFromDiscord(started.rawCode(),
                Long.toString(DISCORD_USER_ID)).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.ENTERED, entered.result());
            String cancelId = DiscordLinkCommandRegistrar.CANCEL_PREFIX + entered.attemptId();

            ComponentResponder wrong = mockComponentResponder();
            pressButton(f, cancelId, OTHER_USER_ID, wrong);
            assertTrue(captureComponentEdit(wrong).getContent().contains("belongs to another account"));

            ComponentResponder ok = mockComponentResponder();
            pressButton(f, cancelId, DISCORD_USER_ID, ok);
            assertTrue(captureComponentEdit(ok).getContent().contains("cancelled"));

            // Code can no longer be entered after cancellation.
            var reenter = f.service().enterCodeFromDiscord(started.rawCode(),
                Long.toString(OTHER_USER_ID)).get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.INVALID_OR_UNAVAILABLE, reenter.result());
        }
    }

    @Test
    void logsRequireAdministratorPermission() throws Exception {
        Fixture f = newFixture("discord-logs");
        try (DatabaseManager db = f.db()) {
            f.service().startLinkingFromMinecraft(UUID.randomUUID(), "Steve").get(5, TimeUnit.SECONDS);

            // DM (no member) denied.
            InteractionResponder dmResponder = mockResponder();
            SlashCommandContext dmCtx = mockContext(DISCORD_USER_ID, dmResponder);
            when(dmCtx.getIntegerOption("page")).thenReturn(OptionalLongEmpty());
            findSubcommand(f.definition(), "logs").getHandler().handle(dmCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(captureEdit(dmResponder).getContent().contains("Administrator permission"));

            // Guild member without admin denied.
            InteractionResponder plainResponder = mockResponder();
            SlashCommandContext plainCtx = mockContext(DISCORD_USER_ID, plainResponder,
                Optional.of(memberWith(DiscordPermissions.SEND_MESSAGES)));
            findSubcommand(f.definition(), "logs").getHandler().handle(plainCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(captureEdit(plainResponder).getContent().contains("Administrator permission"));

            // Guild administrator allowed and sees events.
            InteractionResponder adminResponder = mockResponder();
            SlashCommandContext adminCtx = mockContext(DISCORD_USER_ID, adminResponder,
                Optional.of(memberWith(DiscordPermissions.ADMINISTRATOR)));
            findSubcommand(f.definition(), "logs").getHandler().handle(adminCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            String logs = captureEdit(adminResponder).getContent();
            assertTrue(logs.contains("Connection logs"));
            assertTrue(logs.contains("LINK_STARTED"));
        }
    }


    @Test
    void logsPermissionEdgeCasesFailClosed() throws Exception {
        Fixture f = newFixture("discord-logs-edge");
        try (DatabaseManager db = f.db()) {
            f.service().startLinkingFromMinecraft(UUID.randomUUID(), "Steve").get(5, TimeUnit.SECONDS);

            // MANAGE_GUILD-only member is allowed.
            InteractionResponder mgrResponder = mockResponder();
            SlashCommandContext mgrCtx = mockContext(DISCORD_USER_ID, mgrResponder,
                Optional.of(memberWith(DiscordPermissions.MANAGE_GUILD)));
            findSubcommand(f.definition(), "logs").getHandler().handle(mgrCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(captureEdit(mgrResponder).getContent().contains("Connection logs"));

            // Member with no permission snapshot is denied.
            InteractionResponder noPermsResponder = mockResponder();
            DiscordMember noPerms = new DiscordMember(GUILD_ID, Optional.empty(), Set.of(),
                Optional.empty(), Optional.empty());
            SlashCommandContext noPermsCtx = mockContext(DISCORD_USER_ID, noPermsResponder,
                Optional.of(noPerms));
            findSubcommand(f.definition(), "logs").getHandler().handle(noPermsCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(captureEdit(noPermsResponder).getContent().contains("Administrator permission"));

            // Permission check throwing unexpectedly is denied (fail-closed).
            InteractionResponder boomResponder = mockResponder();
            SlashCommandContext boomCtx = mockContext(DISCORD_USER_ID, boomResponder,
                Optional.of(memberWith(DiscordPermissions.ADMINISTRATOR)));
            InteractionActor boomActor = new InteractionActor(
                new DiscordUser(DISCORD_USER_ID, "tester", Optional.empty(), false),
                Optional.of(memberWith(DiscordPermissions.ADMINISTRATOR)));
            org.mockito.Mockito.when(boomCtx.getActor()).thenReturn(boomActor)
                .thenReturn(boomActor)
                .thenThrow(new RuntimeException("permission backend exploded"));
            findSubcommand(f.definition(), "logs").getHandler().handle(boomCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(captureEdit(boomResponder).getContent().contains("Administrator permission"));
        }
    }

    @Test
    void asyncDatabaseFailureRepliesWithGenericErrorMessage() throws Exception {
        Fixture f = newFixture("discord-fail");
        f.db().shutdown();
        f.db().close();
        InteractionResponder responder = mockResponder();
        findSubcommand(f.definition(), "status").getHandler()
            .handle(mockContext(DISCORD_USER_ID, responder))
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
        String text = captureEdit(responder).getContent();
        assertFalse(text.contains("SQLite"));
        assertTrue(text.contains("Unable to process"));
    }

    @Test
    void elapsedAckDeadlineDoesNotAttemptAnInitialAcknowledgement() throws Exception {
        Fixture f = newFixture("discord-ack-deadline");
        try (DatabaseManager db = f.db()) {
            InteractionResponder responder = mockResponder();
            when(responder.getAckDeadlineState()).thenReturn(AckDeadlineState.DEADLINE_ELAPSED);

            findSubcommand(f.definition(), "help").getHandler()
                .handle(mockContext(DISCORD_USER_ID, responder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

            verify(responder, never()).deferReply(any());
            verify(responder, never()).reply(any(), any());
            verify(responder, never()).editOriginal(any());
        }
    }

    @Test
    void duplicateInitialAcknowledgementStateDoesNotAttemptAnotherAck() throws Exception {
        Fixture f = newFixture("discord-ack-duplicate");
        try (DatabaseManager db = f.db()) {
            InteractionResponder responder = mockResponder();
            when(responder.getAcknowledgementState())
                .thenReturn(AcknowledgementState.INITIAL_ACK_IN_FLIGHT);

            findSubcommand(f.definition(), "help").getHandler()
                .handle(mockContext(DISCORD_USER_ID, responder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

            verify(responder, never()).deferReply(any());
            verify(responder, never()).reply(any(), any());
        }
    }

    @Test
    void discord10062IsLoggedAsExpiredAndNeverRetried() throws Exception {
        Fixture f = newFixture("discord-ack-expired");
        try (DatabaseManager db = f.db()) {
            InteractionResponder responder = mockResponder();
            InteractionDeliveryException expired = new InteractionDeliveryException(
                InteractionFailureReason.INTERACTION_EXPIRED,
                "Discord rejected the initial acknowledgement with 10062");
            when(responder.deferReply(any())).thenReturn(CompletableFuture.failedFuture(expired));
            when(responder.getAcknowledgementState())
                .thenReturn(AcknowledgementState.PENDING, AcknowledgementState.UNCERTAIN);
            when(responder.getTokenState())
                .thenReturn(TokenState.BEFORE_ACK, TokenState.DISCORD_EXPIRED);

            Logger logger = Logger.getLogger("test");
            java.util.List<String> records = new java.util.concurrent.CopyOnWriteArrayList<>();
            java.util.logging.Handler handler = new java.util.logging.Handler() {
                @Override
                public void publish(java.util.logging.LogRecord record) {
                    records.add(record.getMessage());
                }
                @Override public void flush() {}
                @Override public void close() {}
            };
            logger.addHandler(handler);
            try {
                ExecutionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                    ExecutionException.class,
                    () -> findSubcommand(f.definition(), "help").getHandler()
                        .handle(mockContext(DISCORD_USER_ID, responder))
                        .toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals(expired, failure.getCause());
                assertTrue(records.stream().anyMatch(message ->
                    message.contains("classification=INTERACTION_EXPIRED")));
            } finally {
                logger.removeHandler(handler);
            }

            verify(responder, times(1)).deferReply(any());
            verify(responder, never()).reply(any(), any());
            verify(responder, never()).editOriginal(any());
        }
    }

    @Test
    void uncertainInitialAckUsesOnlyCorePermittedBestEffortEdit() throws Exception {
        Fixture f = newFixture("discord-ack-uncertain");
        try (DatabaseManager db = f.db()) {
            InteractionResponder responder = mockResponder();
            when(responder.deferReply(any())).thenReturn(CompletableFuture.failedFuture(
                new InteractionDeliveryException(
                    InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE, "transport timeout")));
            when(responder.getAcknowledgementState())
                .thenReturn(AcknowledgementState.PENDING, AcknowledgementState.UNCERTAIN);

            findSubcommand(f.definition(), "help").getHandler()
                .handle(mockContext(DISCORD_USER_ID, responder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

            verify(responder, times(1)).deferReply(any());
            assertTrue(captureEdit(responder).getContent().contains("Unable to process"));
            verify(responder, never()).reply(any(), any());
        }
    }

    @Test
    void failedDeferredResponseDeliveryIsPropagatedWithoutAnotherEditAttempt() throws Exception {
        Fixture f = newFixture("discord-edit-failure");
        try (DatabaseManager db = f.db()) {
            InteractionResponder responder = mockResponder();
            InteractionDeliveryException deliveryFailure = new InteractionDeliveryException(
                InteractionFailureReason.DISCORD_API_ERROR, "Discord rejected response edit");
            when(responder.editOriginal(any()))
                .thenReturn(CompletableFuture.failedFuture(deliveryFailure));

            ExecutionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                ExecutionException.class,
                () -> findSubcommand(f.definition(), "help").getHandler()
                    .handle(mockContext(DISCORD_USER_ID, responder))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS));

            assertEquals(deliveryFailure, failure.getCause());
            verify(responder, times(1)).deferReply(any());
            verify(responder, times(1)).editOriginal(any());
            verify(responder, never()).reply(any(), any());
        }
    }

    @Test
    void runtimeFailsInWebhookModeAndRegistersCommandsOnceInBotMode() throws Exception {
        Path dataDir = Files.createDirectory(tempDir.resolve("plugin-data"));
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dataDir.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        LinkedPlayerConfig config = new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 5000, "hmac.key");

        LinkedPlayerRuntime webhookRuntime = new LinkedPlayerRuntime(plugin, config);
        webhookRuntime.start();
        try {
            MineBridgeExtensionContext webhookCtx = mock(MineBridgeExtensionContext.class);
            MineBridgeAPI webhookApi = mock(MineBridgeAPI.class);
            when(webhookCtx.getApi()).thenReturn(webhookApi);
            when(webhookApi.getIntegrationMode()).thenReturn(IntegrationMode.WEBHOOK);
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> webhookRuntime.extensionEnabled(webhookCtx));
            assertTrue(ex.getMessage().contains("WEBHOOK"));
        } finally {
            webhookRuntime.shutdownOnce();
        }

        Path botDir = Files.createDirectory(tempDir.resolve("plugin-data-bot"));
        when(plugin.getDataFolder()).thenReturn(botDir.toFile());
        LinkedPlayerRuntime botRuntime = new LinkedPlayerRuntime(plugin, config);
        botRuntime.start();
        try {
            MineBridgeExtensionContext botCtx = mock(MineBridgeExtensionContext.class);
            MineBridgeAPI botApi = mock(MineBridgeAPI.class);
            SlashCommandRegistrar registrar = mock(SlashCommandRegistrar.class);
            ComponentRegistrar components = mock(ComponentRegistrar.class);
            when(botCtx.getApi()).thenReturn(botApi);
            when(botApi.getIntegrationMode()).thenReturn(IntegrationMode.BOT);
            when(botCtx.getSlashCommands()).thenReturn(registrar);
            when(botCtx.getComponents()).thenReturn(components);

            botRuntime.extensionEnabled(botCtx);
            botRuntime.extensionEnabled(botCtx);
            verify(registrar, times(1)).register(any());
            verify(components, times(1)).registerButton(
                eqPrefix(DiscordLinkCommandRegistrar.CONFIRM_PREFIX), any(), any());
            verify(components, times(1)).registerButton(
                eqPrefix(DiscordLinkCommandRegistrar.CANCEL_PREFIX), any(), any());

            botRuntime.shutdownOnce();
            verify(registrar, times(1)).unregister("link", CommandScope.global());
            verify(components, times(1)).unregisterButton(
                org.mockito.ArgumentMatchers.eq(DiscordLinkCommandRegistrar.CONFIRM_PREFIX), any());
        } finally {
            botRuntime.shutdownOnce();
        }
    }

    private static String eqPrefix(String prefix) {
        org.mockito.ArgumentMatcher<String> m = v -> prefix.equals(v);
        return org.mockito.ArgumentMatchers.argThat(m);
    }

    private static java.util.OptionalLong OptionalLongEmpty() {
        return java.util.OptionalLong.empty();
    }

    private static DiscordMember memberWith(DiscordPermissions permissions) {
        return new DiscordMember(GUILD_ID, Optional.empty(), Set.of(),
            Optional.of(permissions), Optional.empty());
    }

    private void pressButton(Fixture f, String componentId, long actorId,
                             ComponentResponder responder) throws Exception {
        ButtonInteractionContext ctx = mock(ButtonInteractionContext.class);
        when(ctx.getComponentId()).thenReturn(componentId);
        when(ctx.getActor()).thenReturn(new InteractionActor(
            new DiscordUser(actorId, "actor", Optional.empty(), false), Optional.empty()));
        when(ctx.getResponder()).thenReturn(responder);
        ComponentRegistrar registrar = mock(ComponentRegistrar.class);
        ArgumentCaptor<com.minebridge.api.component.ButtonInteractionHandler> handlerCaptor =
            ArgumentCaptor.forClass(com.minebridge.api.component.ButtonInteractionHandler.class);
        f.registrar().registerComponents(registrar);
        verify(registrar, times(2)).registerButton(any(), any(), handlerCaptor.capture());
        var handlers = handlerCaptor.getAllValues();
        var handler = handlers.get(componentId.startsWith(DiscordLinkCommandRegistrar.CONFIRM_PREFIX) ? 0 : 1);
        handler.handle(ctx).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static SubcommandDefinition findSubcommand(SlashCommandDefinition def, String name) {
        return def.getSubcommands().stream()
            .filter(sub -> sub.getName().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static CommandReply captureEdit(InteractionResponder responder) {
        ArgumentCaptor<CommandReply> captor = ArgumentCaptor.forClass(CommandReply.class);
        verify(responder).editOriginal(captor.capture());
        return captor.getValue();
    }

    private static CommandReply captureComponentEdit(ComponentResponder responder) {
        return captureEdit(responder);
    }

    private static InteractionResponder mockResponder() {
        InteractionResponder responder = mock(InteractionResponder.class);
        when(responder.deferReply(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.reply(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.editOriginal(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.getAcknowledgementState()).thenReturn(AcknowledgementState.PENDING);
        when(responder.getAckDeadlineState()).thenReturn(AckDeadlineState.WITHIN_DEADLINE);
        when(responder.getTokenState()).thenReturn(TokenState.BEFORE_ACK);
        return responder;
    }

    private static ComponentResponder mockComponentResponder() {
        ComponentResponder responder = mock(ComponentResponder.class);
        when(responder.deferEdit()).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.editOriginal(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.getAcknowledgementState()).thenReturn(AcknowledgementState.PENDING);
        when(responder.getAckDeadlineState()).thenReturn(AckDeadlineState.WITHIN_DEADLINE);
        when(responder.getTokenState()).thenReturn(TokenState.BEFORE_ACK);
        return responder;
    }

    private static SlashCommandContext mockContext(long userId, InteractionResponder responder) {
        return mockContext(userId, responder, Optional.empty());
    }

    private static SlashCommandContext mockContext(
        long userId, InteractionResponder responder, Optional<DiscordMember> member) {
        SlashCommandContext ctx = mock(SlashCommandContext.class);
        when(ctx.getActor()).thenReturn(new InteractionActor(
            new DiscordUser(userId, "tester", Optional.empty(), false), member));
        when(ctx.getResponder()).thenReturn(responder);
        when(ctx.getIntegerOption("page")).thenReturn(java.util.OptionalLong.empty());
        return ctx;
    }

    @Test
    void statusDisplaysUnavailableRoleAndBanSyncIntegrations() throws Exception {
        Fixture f = newFixture("discord-status-unavailable");
        try (DatabaseManager db = f.db()) {
            RoleSyncService unavailableRoleSync = new RoleSyncService(
                true, GUILD_ID, 100000000000000999L, true, 0, 0,
                new UnavailableDiscordRoleGateway(),
                new DatabaseAuditLogger(f.auditRepo(), Logger.getLogger("test")),
                Clock.systemUTC(), Executors.newSingleThreadScheduledExecutor());
            DiscordLinkCommandRegistrar registrar = new DiscordLinkCommandRegistrar(
                f.service(), unavailableRoleSync, true, f.auditRepo(),
                new DatabaseAuditLogger(f.auditRepo(), Logger.getLogger("test")),
                Logger.getLogger("test"), () -> true);
            SlashCommandDefinition def = registrar.buildDefinition();

            UUID mcUuid = UUID.randomUUID();
            var started = f.service().startLinkingFromMinecraft(mcUuid, "Alex").get(5, TimeUnit.SECONDS);
            var entered = f.service().enterCodeFromDiscord(started.rawCode(), Long.toString(DISCORD_USER_ID))
                .get(5, TimeUnit.SECONDS);
            f.service().confirmLinkingAttempt(entered.attemptId(), Long.toString(DISCORD_USER_ID))
                .get(5, TimeUnit.SECONDS);
            unavailableRoleSync.grantOnLink(Long.toString(DISCORD_USER_ID), mcUuid.toString())
                .get(5, TimeUnit.SECONDS);

            InteractionResponder responder = mockResponder();
            SlashCommandContext ctx = mockContext(DISCORD_USER_ID, responder);
            findSubcommand(def, "status").getHandler().handle(ctx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            CommandReply reply = captureEdit(responder);
            assertTrue(reply.getContent().contains("Minecraft username: Alex"));
            assertTrue(reply.getContent().contains(mcUuid.toString()));
            assertTrue(reply.getContent().contains("Role sync: Unavailable"));
            assertTrue(reply.getContent().contains("Ban sync: Unavailable"));
        }
    }
}
