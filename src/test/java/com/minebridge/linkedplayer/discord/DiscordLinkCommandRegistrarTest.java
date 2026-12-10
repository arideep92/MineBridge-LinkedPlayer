package com.minebridge.linkedplayer.discord;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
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
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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

class DiscordLinkCommandRegistrarTest {
    private static final long DISCORD_USER_ID = 100000000000000555L;

    @TempDir
    Path tempDir;

    @Test
    void registersAllFourSubcommandsAndExecutesEphemeralEndToEndWorkflow() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("discord-e2e.db"))) {
            db.initialize();
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac.key")).secret());
            Clock clock = Clock.systemUTC();
            LinkingService service = new LinkingService(
                new LinkAttemptRepository(db), hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock));

            DiscordLinkCommandRegistrar registrar =
                new DiscordLinkCommandRegistrar(service, Logger.getLogger("test"), () -> true);
            SlashCommandRegistrar coreRegistrar = mock(SlashCommandRegistrar.class);
            registrar.register(coreRegistrar);

            ArgumentCaptor<SlashCommandDefinition> defCaptor =
                ArgumentCaptor.forClass(SlashCommandDefinition.class);
            verify(coreRegistrar).register(defCaptor.capture());
            SlashCommandDefinition def = defCaptor.getValue();
            assertEquals("link", def.getName());
            assertEquals(4, def.getSubcommands().size());

            // /link start
            InteractionResponder startResponder = mockResponder();
            SlashCommandContext startCtx = mockContext(DISCORD_USER_ID, startResponder);
            findSubcommand(def, "start").getHandler().handle(startCtx)
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

            verify(startResponder).deferReply(ResponseVisibility.EPHEMERAL);
            verify(startResponder, never()).reply(any(), any());
            ArgumentCaptor<CommandReply> startReply = ArgumentCaptor.forClass(CommandReply.class);
            verify(startResponder).editOriginal(startReply.capture());
            String replyText = startReply.getValue().getContent();
            assertTrue(replyText.contains("/linkedplayer redeem "));

            // Extract raw code from the ephemeral reply and redeem in domain service
            String rawCode = replyText.split("`")[1];
            UUID mcUuid = UUID.randomUUID();
            assertEquals(LinkingService.RedeemResult.CLAIMED,
                service.redeemCode(rawCode, mcUuid, "DiscordTester").get(5, TimeUnit.SECONDS));

            // /link confirm
            InteractionResponder confirmResponder = mockResponder();
            findSubcommand(def, "confirm").getHandler().handle(mockContext(DISCORD_USER_ID, confirmResponder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(confirmResponder).deferReply(ResponseVisibility.EPHEMERAL);
            ArgumentCaptor<CommandReply> confirmReply = ArgumentCaptor.forClass(CommandReply.class);
            verify(confirmResponder).editOriginal(confirmReply.capture());
            assertTrue(confirmReply.getValue().getContent().contains("permanently linked"));

            // /link status
            InteractionResponder statusResponder = mockResponder();
            findSubcommand(def, "status").getHandler().handle(mockContext(DISCORD_USER_ID, statusResponder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            ArgumentCaptor<CommandReply> statusReply = ArgumentCaptor.forClass(CommandReply.class);
            verify(statusResponder).editOriginal(statusReply.capture());
            assertTrue(statusReply.getValue().getContent().contains(mcUuid.toString()));

            // /link unlink
            InteractionResponder unlinkResponder = mockResponder();
            findSubcommand(def, "unlink").getHandler().handle(mockContext(DISCORD_USER_ID, unlinkResponder))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
            ArgumentCaptor<CommandReply> unlinkReply = ArgumentCaptor.forClass(CommandReply.class);
            verify(unlinkResponder).editOriginal(unlinkReply.capture());
            assertTrue(unlinkReply.getValue().getContent().contains("unlinked"));
        }
    }

    @Test
    void asyncDatabaseFailureRepliesWithGenericErrorMessage() throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("discord-fail.db"));
        db.initialize();
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-fail.key")).secret());
        Clock clock = Clock.systemUTC();
        LinkingService service = new LinkingService(
            new LinkAttemptRepository(db), hmac, new LinkingCodeGenerator(), clock,
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock));
        db.close();

        DiscordLinkCommandRegistrar registrar =
            new DiscordLinkCommandRegistrar(service, Logger.getLogger("test"), () -> true);
        SlashCommandDefinition def = registrar.buildDefinition();
        InteractionResponder responder = mockResponder();

        findSubcommand(def, "start").getHandler().handle(mockContext(DISCORD_USER_ID, responder))
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
        ArgumentCaptor<CommandReply> reply = ArgumentCaptor.forClass(CommandReply.class);
        verify(responder).editOriginal(reply.capture());
        assertFalse(reply.getValue().getContent().contains("SQLite"));
        assertTrue(reply.getValue().getContent().contains("Unable to process"));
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
            when(botCtx.getApi()).thenReturn(botApi);
            when(botApi.getIntegrationMode()).thenReturn(IntegrationMode.BOT);
            when(botCtx.getSlashCommands()).thenReturn(registrar);

            botRuntime.extensionEnabled(botCtx);
            botRuntime.extensionEnabled(botCtx);
            verify(registrar, times(1)).register(any());

            botRuntime.shutdownOnce();
            verify(registrar, times(1)).unregister("link", CommandScope.global());
        } finally {
            botRuntime.shutdownOnce();
        }
    }

    private static SubcommandDefinition findSubcommand(SlashCommandDefinition def, String name) {
        return def.getSubcommands().stream()
            .filter(sub -> sub.getName().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static InteractionResponder mockResponder() {
        InteractionResponder responder = mock(InteractionResponder.class);
        when(responder.deferReply(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.reply(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(responder.editOriginal(any())).thenReturn(CompletableFuture.completedFuture(null));
        return responder;
    }

    private static SlashCommandContext mockContext(long userId, InteractionResponder responder) {
        SlashCommandContext ctx = mock(SlashCommandContext.class);
        when(ctx.getActor()).thenReturn(new InteractionActor(
            new DiscordUser(userId, "tester", Optional.empty(), false), Optional.empty()));
        when(ctx.getResponder()).thenReturn(responder);
        return ctx;
    }
}
