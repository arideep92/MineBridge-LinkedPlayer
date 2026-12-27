package com.minebridge.linkedplayer.auth;

import com.minebridge.linkedplayer.auth.FloodgateAuthProvider.FloodgateIdentity;
import com.minebridge.linkedplayer.auth.FloodgateAuthProvider.ReflectiveFloodgateBridge;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AuthResult;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AuthState;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.api.player.FloodgatePlayer;
import org.geysermc.floodgate.util.LinkedPlayer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies {@link FloodgateAuthProvider.ReflectiveFloodgateBridge} directly against
 * the real published {@code org.geysermc.floodgate:api} bytecode (test-only dependency;
 * never bundled into the production shaded JAR).
 */
class FloodgateApiContractTest {

    private static final UUID BEDROCK_UUID = UUID.fromString("00000000-0000-0000-0009-01f987654321");
    private static final UUID LINKED_JAVA_UUID = UUID.fromString("12345678-1234-4234-8234-1234567890ab");
    private static final String TEST_XUID = "2535400000000001";

    @Test
    void realFloodgateApiExposesExactMethodsAndReturnTypesExpectedByReflection() throws Exception {
        Method getInstance = FloodgateApi.class.getMethod("getInstance");
        assertTrue(Modifier.isStatic(getInstance.getModifiers()));
        assertEquals(FloodgateApi.class, getInstance.getReturnType());

        Method isFloodgatePlayer = FloodgateApi.class.getMethod("isFloodgatePlayer", UUID.class);
        assertEquals(boolean.class, isFloodgatePlayer.getReturnType());

        Method getPlayer = FloodgateApi.class.getMethod("getPlayer", UUID.class);
        assertEquals(FloodgatePlayer.class, getPlayer.getReturnType());

        Method getCorrectUuid = FloodgatePlayer.class.getMethod("getCorrectUniqueId");
        assertEquals(UUID.class, getCorrectUuid.getReturnType());

        Method getXuid = FloodgatePlayer.class.getMethod("getXuid");
        assertEquals(String.class, getXuid.getReturnType());

        Method isLinked = FloodgatePlayer.class.getMethod("isLinked");
        assertEquals(boolean.class, isLinked.getReturnType());

        Method getLinkedPlayer = FloodgatePlayer.class.getMethod("getLinkedPlayer");
        assertEquals(LinkedPlayer.class, getLinkedPlayer.getReturnType());

        Method getJavaUniqueId = LinkedPlayer.class.getMethod("getJavaUniqueId");
        assertEquals(UUID.class, getJavaUniqueId.getReturnType());
    }

    @Test
    void reflectiveBridgeReadsRealFloodgateApiAndFloodgatePlayerInstances() throws Exception {
        FloodgateApi fakeApi = mock(FloodgateApi.class);
        FloodgatePlayer bedrockPlayer = mock(FloodgatePlayer.class);
        when(bedrockPlayer.getCorrectUniqueId()).thenReturn(BEDROCK_UUID);
        when(bedrockPlayer.getXuid()).thenReturn(TEST_XUID);
        when(bedrockPlayer.isLinked()).thenReturn(false);
        when(bedrockPlayer.getLinkedPlayer()).thenReturn(null);

        LinkedPlayer realLinked = LinkedPlayer.of("JavaName", LINKED_JAVA_UUID, BEDROCK_UUID);
        FloodgatePlayer linkedBedrockPlayer = mock(FloodgatePlayer.class);
        when(linkedBedrockPlayer.getCorrectUniqueId()).thenReturn(LINKED_JAVA_UUID);
        when(linkedBedrockPlayer.getXuid()).thenReturn(TEST_XUID);
        when(linkedBedrockPlayer.isLinked()).thenReturn(true);
        when(linkedBedrockPlayer.getLinkedPlayer()).thenReturn(realLinked);

        when(fakeApi.isFloodgatePlayer(BEDROCK_UUID)).thenReturn(true);
        when(fakeApi.getPlayer(BEDROCK_UUID)).thenReturn(bedrockPlayer);
        when(fakeApi.isFloodgatePlayer(LINKED_JAVA_UUID)).thenReturn(true);
        when(fakeApi.getPlayer(LINKED_JAVA_UUID)).thenReturn(linkedBedrockPlayer);

        Field instanceField = findStaticApiInstanceField();
        instanceField.setAccessible(true);
        Object previous = instanceField.get(null);
        try {
            // Uninitialized state -> getInstance() == null
            instanceField.set(null, null);
            ReflectiveFloodgateBridge bridge = new ReflectiveFloodgateBridge();
            Server server = serverWithFloodgateEnabled();
            assertTrue(bridge.isApiClassPresent(server));
            assertFalse(bridge.isApiInitialized(server));

            // Initialized state -> real reflection end-to-end
            instanceField.set(null, fakeApi);
            assertTrue(bridge.isApiInitialized(server));
            assertTrue(bridge.isFloodgatePlayer(BEDROCK_UUID));

            FloodgateIdentity unlinkedId = bridge.getPlayerIdentity(BEDROCK_UUID);
            assertNotNull(unlinkedId);
            assertEquals(BEDROCK_UUID, unlinkedId.correctUniqueId());
            assertEquals(TEST_XUID, unlinkedId.xuid());
            assertFalse(unlinkedId.linked());
            assertNull(unlinkedId.linkedJavaUniqueId());

            FloodgateIdentity linkedId = bridge.getPlayerIdentity(LINKED_JAVA_UUID);
            assertNotNull(linkedId);
            assertEquals(LINKED_JAVA_UUID, linkedId.correctUniqueId());
            assertTrue(linkedId.linked());
            assertEquals(LINKED_JAVA_UUID, linkedId.linkedJavaUniqueId());

            FloodgateAuthProvider provider = new FloodgateAuthProvider(bridge);
            provider.validateStartup(server);

            Player onlineBedrock = onlinePlayer(server, "NoPrefixName", BEDROCK_UUID);
            AuthResult r1 = provider.verify(onlineBedrock);
            assertEquals(AuthState.AUTHENTICATED, r1.state());
            assertEquals(BEDROCK_UUID, r1.identityUuid());

            Player onlineLinked = onlinePlayer(server, "JavaName", LINKED_JAVA_UUID);
            AuthResult r2 = provider.verify(onlineLinked);
            assertEquals(AuthState.AUTHENTICATED, r2.state());
            assertEquals(LINKED_JAVA_UUID, r2.identityUuid());
        } finally {
            instanceField.set(null, previous);
        }
    }

    private static Field findStaticApiInstanceField() {
        for (Class<?> c = FloodgateApi.class; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == FloodgateApi.class) {
                    return f;
                }
            }
        }
        try {
            Class<?> holder = Class.forName("org.geysermc.floodgate.api.InstanceHolder");
            for (Field f : holder.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == FloodgateApi.class) {
                    return f;
                }
            }
        } catch (ClassNotFoundException ignored) {
        }
        throw new AssertionError("Could not locate FloodgateApi static instance field");
    }

    private static Server serverWithFloodgateEnabled() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        Plugin fg = mock(Plugin.class);
        when(fg.isEnabled()).thenReturn(true);
        when(server.getPluginManager()).thenReturn(pm);
        when(pm.getPlugin(FloodgateAuthProvider.FLOODGATE_PLUGIN_NAME)).thenReturn(fg);
        return server;
    }

    private static Player onlinePlayer(Server server, String name, UUID uuid) {
        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        when(player.getServer()).thenReturn(server);
        when(player.getName()).thenReturn(name);
        when(player.getUniqueId()).thenReturn(uuid);
        return player;
    }
}
