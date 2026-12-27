package com.minebridge.linkedplayer.auth;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AvailabilityStatus;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthProviderLifecycleTest {

    private static final UUID PLAYER_UUID = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");

    @Test
    void authMeDistinguishesNotInstalledDisabledApiUnavailableNotInitializedAndAvailable() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        when(server.getPluginManager()).thenReturn(pm);

        AtomicBoolean enabled = new AtomicBoolean(false);
        AtomicBoolean apiPresent = new AtomicBoolean(true);
        AtomicBoolean apiInit = new AtomicBoolean(false);
        AtomicBoolean loggedIn = new AtomicBoolean(false);

        AuthMeAuthProvider provider = new AuthMeAuthProvider(new AuthMeAuthProvider.AuthMeBridge() {
            @Override public boolean isApiAvailable() { return apiPresent.get(); }
            @Override public boolean isApiInitialized() { return apiInit.get(); }
            @Override public boolean isPluginEnabled(Server s) { return enabled.get(); }
            @Override public boolean isAuthenticated(Player player) { return loggedIn.get(); }
        });

        // 1. Not installed
        assertEquals(AvailabilityStatus.NOT_INSTALLED, provider.checkAvailability(server).status());
        assertThrows(IllegalStateException.class, () -> provider.validateStartup(server));

        // 2. Installed but NOT yet enabled (simulates Paper onLoad phase)
        Plugin authMePlugin = mock(Plugin.class);
        when(pm.getPlugin("AuthMe")).thenReturn(authMePlugin);
        assertEquals(AvailabilityStatus.DISABLED, provider.checkAvailability(server).status());
        IllegalStateException disabledEx = assertThrows(
            IllegalStateException.class, () -> provider.validateStartup(server));
        assertTrue(disabledEx.getMessage().contains("DISABLED"));

        // 3. Enabled, API class unavailable
        enabled.set(true);
        apiPresent.set(false);
        assertEquals(AvailabilityStatus.API_UNAVAILABLE, provider.checkAvailability(server).status());

        // 4. Enabled, API class present, getInstance() not initialized yet
        apiPresent.set(true);
        apiInit.set(false);
        assertEquals(AvailabilityStatus.API_NOT_INITIALIZED, provider.checkAvailability(server).status());

        // 5. Enabled and initialized (simulates Paper onEnable phase)
        apiInit.set(true);
        assertEquals(AvailabilityStatus.AVAILABLE, provider.checkAvailability(server).status());
        provider.validateStartup(server);

        // Authentication checks remain strict after startup
        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        when(player.getServer()).thenReturn(server);
        when(player.getUniqueId()).thenReturn(PLAYER_UUID);
        assertFalse(provider.isAuthenticated(player));
        loggedIn.set(true);
        assertTrue(provider.isAuthenticated(player));
    }

    @Test
    void allOtherOptionalProvidersDistinguishLifecycleAvailabilityStates() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        when(server.getPluginManager()).thenReturn(pm);

        // nLogin
        when(pm.getPlugin("nLogin")).thenReturn(mock(Plugin.class));
        NLoginAuthProvider nLogin = new NLoginAuthProvider(new NLoginAuthProvider.NLoginBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isApiAvailable() { return false; }
            @Override public boolean isAuthenticated(String name) { return false; }
        });
        assertEquals(AvailabilityStatus.API_NOT_INITIALIZED, nLogin.checkAvailability(server).status());

        // OpeNLogin
        when(pm.getPlugin("OpeNLogin")).thenReturn(mock(Plugin.class));
        OpenLoginAuthProvider openLogin = new OpenLoginAuthProvider(new OpenLoginAuthProvider.OpenLoginBridge() {
            @Override public boolean isApiClassPresent(Server s) { return true; }
            @Override public boolean isApiAvailable(Server s) { return false; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isAuthenticated(Server s, String name) { return false; }
        });
        assertEquals(AvailabilityStatus.API_NOT_INITIALIZED, openLogin.checkAvailability(server).status());

        // LibreLogin
        when(pm.getPlugin("LibreLogin")).thenReturn(mock(Plugin.class));
        LibreLoginAuthProvider libreLogin = new LibreLoginAuthProvider(new LibreLoginAuthProvider.LibreLoginBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isApiAvailable() { return false; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isAuthorized(Player player) { return false; }
        });
        assertEquals(AvailabilityStatus.API_NOT_INITIALIZED, libreLogin.checkAvailability(server).status());

        // LoginSecurity
        when(pm.getPlugin("LoginSecurity")).thenReturn(mock(Plugin.class));
        LoginSecurityAuthProvider loginSecurity = new LoginSecurityAuthProvider(
            new LoginSecurityAuthProvider.LoginSecurityBridge() {
                @Override public boolean isApiAvailable() { return true; }
                @Override public boolean isApiInitialized() { return false; }
                @Override public boolean isPluginEnabled(Server s) { return true; }
                @Override public boolean isLoggedIn(Player player) { return false; }
            });
        assertEquals(AvailabilityStatus.API_NOT_INITIALIZED, loginSecurity.checkAvailability(server).status());

        // SparkLogin
        SparkLoginUnsupportedAuthProvider spark = new SparkLoginUnsupportedAuthProvider();
        assertEquals(AvailabilityStatus.NOT_INSTALLED, spark.checkAvailability(server).status());
        when(pm.getPlugin("SparkLogin")).thenReturn(mock(Plugin.class));
        assertEquals(AvailabilityStatus.UNSUPPORTED, spark.checkAvailability(server).status());
    }

    @Test
    void registryReportsPreciseDisabledAndNotInstalledDiagnostics() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        when(server.getPluginManager()).thenReturn(pm);
        Plugin disabledAuthMe = mock(Plugin.class);
        when(disabledAuthMe.isEnabled()).thenReturn(false);
        when(pm.getPlugin("AuthMe")).thenReturn(disabledAuthMe);

        AuthProviderRegistry registry = new AuthProviderRegistry(List.of(
            new AuthProviderRegistry.RegisteredProvider("authme", "AuthMe", true,
                () -> new AuthMeAuthProvider(new AuthMeAuthProvider.AuthMeBridge() {
                    @Override public boolean isApiAvailable() { return true; }
                    @Override public boolean isPluginEnabled(Server s) { return false; }
                    @Override public boolean isAuthenticated(Player player) { return false; }
                })),
            new AuthProviderRegistry.RegisteredProvider("nlogin", "nLogin", true, NLoginAuthProvider::new)
        ));

        AuthProviderRegistry.DetectionOutcome outcome = registry.detectAvailable(server);
        assertTrue(outcome.availableProviders().isEmpty());
        assertTrue(outcome.diagnostics().stream().anyMatch(d -> d.contains("authme: DISABLED")));
        assertTrue(outcome.diagnostics().stream().anyMatch(d -> d.contains("nlogin: NOT_INSTALLED")));
    }
}
