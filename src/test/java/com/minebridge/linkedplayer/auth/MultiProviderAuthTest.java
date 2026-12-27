package com.minebridge.linkedplayer.auth;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AuthResult;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AuthState;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MultiProviderAuthTest {

    private static final UUID PLAYER_UUID = UUID.fromString("12345678-1234-4234-8234-1234567890ab");

    @Test
    void nLoginHandlesReadyAuthUnauthUnavailableAndExceptions() {
        Server server = mock(Server.class);
        Player player = onlinePlayer(server, "Steve", PLAYER_UUID);

        // Absent / not enabled -> PROVIDER_UNAVAILABLE
        NLoginAuthProvider absent = new NLoginAuthProvider(new NLoginAuthProvider.NLoginBridge() {
            @Override public boolean isApiClassPresent() { return false; }
            @Override public boolean isPluginEnabled(Server s) { return false; }
            @Override public boolean isApiAvailable() { return false; }
            @Override public boolean isAuthenticated(String name) { return true; }
        });
        assertThrows(IllegalStateException.class, () -> absent.validateStartup(server));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, absent.verify(player).state());
        assertFalse(absent.isAuthenticated(player));

        // API class present, plugin enabled, but isAvailable() == false -> UNKNOWN
        NLoginAuthProvider notReady = new NLoginAuthProvider(new NLoginAuthProvider.NLoginBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isApiAvailable() { return false; }
            @Override public boolean isAuthenticated(String name) { return true; }
        });
        assertEquals(AuthState.UNKNOWN, notReady.verify(player).state());
        assertFalse(notReady.isAuthenticated(player));

        // Authenticated -> AUTHENTICATED
        NLoginAuthProvider authed = new NLoginAuthProvider(new NLoginAuthProvider.NLoginBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isApiAvailable() { return true; }
            @Override public boolean isAuthenticated(String name) { return "Steve".equals(name); }
        });
        AuthResult ok = authed.verify(player);
        assertEquals(AuthState.AUTHENTICATED, ok.state());
        assertTrue(ok.authenticated());
        assertEquals(PLAYER_UUID, ok.identityUuid());

        // Unauthenticated -> NOT_AUTHENTICATED
        Player other = onlinePlayer(server, "Alex", PLAYER_UUID);
        assertEquals(AuthState.NOT_AUTHENTICATED, authed.verify(other).state());

        // Exception -> UNKNOWN (never authenticated)
        NLoginAuthProvider throwing = new NLoginAuthProvider(new NLoginAuthProvider.NLoginBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isApiAvailable() { return true; }
            @Override public boolean isAuthenticated(String name) { throw new RuntimeException("boom"); }
        });
        assertEquals(AuthState.UNKNOWN, throwing.verify(player).state());
        assertFalse(throwing.isAuthenticated(player));
    }

    @Test
    void openLoginHandlesAuthUnauthUnavailableAndExceptions() {
        Server server = mock(Server.class);
        Player player = onlinePlayer(server, "Steve", PLAYER_UUID);

        OpenLoginAuthProvider unavailable = new OpenLoginAuthProvider(new OpenLoginAuthProvider.OpenLoginBridge() {
            @Override public boolean isApiAvailable(Server s) { return false; }
            @Override public boolean isPluginEnabled(Server s) { return false; }
            @Override public boolean isAuthenticated(Server s, String name) { return true; }
        });
        assertThrows(IllegalStateException.class, () -> unavailable.validateStartup(server));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, unavailable.verify(player).state());

        OpenLoginAuthProvider active = new OpenLoginAuthProvider(new OpenLoginAuthProvider.OpenLoginBridge() {
            @Override public boolean isApiAvailable(Server s) { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isAuthenticated(Server s, String name) { return "Steve".equals(name); }
        });
        assertEquals(AuthState.AUTHENTICATED, active.verify(player).state());
        assertEquals(AuthState.NOT_AUTHENTICATED, active.verify(onlinePlayer(server, "Guest", PLAYER_UUID)).state());

        OpenLoginAuthProvider throwing = new OpenLoginAuthProvider(new OpenLoginAuthProvider.OpenLoginBridge() {
            @Override public boolean isApiAvailable(Server s) { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isAuthenticated(Server s, String name) { throw new IllegalStateException("err"); }
        });
        assertEquals(AuthState.UNKNOWN, throwing.verify(player).state());
    }

    @Test
    void libreLoginHandlesAuthUnauthUnavailableAndExceptions() {
        Server server = mock(Server.class);
        Player player = onlinePlayer(server, "Steve", PLAYER_UUID);

        LibreLoginAuthProvider unavailable = new LibreLoginAuthProvider(new LibreLoginAuthProvider.LibreLoginBridge() {
            @Override public boolean isApiAvailable() { return false; }
            @Override public boolean isPluginEnabled(Server s) { return false; }
            @Override public boolean isAuthorized(Player p) { return true; }
        });
        assertThrows(IllegalStateException.class, () -> unavailable.validateStartup(server));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, unavailable.verify(player).state());

        LibreLoginAuthProvider active = new LibreLoginAuthProvider(new LibreLoginAuthProvider.LibreLoginBridge() {
            @Override public boolean isApiAvailable() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isAuthorized(Player p) { return p == player; }
        });
        assertEquals(AuthState.AUTHENTICATED, active.verify(player).state());
        assertEquals(AuthState.NOT_AUTHENTICATED, active.verify(onlinePlayer(server, "Other", PLAYER_UUID)).state());

        LibreLoginAuthProvider throwing = new LibreLoginAuthProvider(new LibreLoginAuthProvider.LibreLoginBridge() {
            @Override public boolean isApiAvailable() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isAuthorized(Player p) { throw new RuntimeException("boom"); }
        });
        assertEquals(AuthState.UNKNOWN, throwing.verify(player).state());
    }

    @Test
    void loginSecurityHandlesAuthUnauthUnavailableAndExceptions() {
        Server server = mock(Server.class);
        Player player = onlinePlayer(server, "Steve", PLAYER_UUID);

        LoginSecurityAuthProvider unavailable = new LoginSecurityAuthProvider(
            new LoginSecurityAuthProvider.LoginSecurityBridge() {
                @Override public boolean isApiAvailable() { return false; }
                @Override public boolean isPluginEnabled(Server s) { return false; }
                @Override public boolean isLoggedIn(Player p) { return true; }
            });
        assertThrows(IllegalStateException.class, () -> unavailable.validateStartup(server));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, unavailable.verify(player).state());

        LoginSecurityAuthProvider active = new LoginSecurityAuthProvider(
            new LoginSecurityAuthProvider.LoginSecurityBridge() {
                @Override public boolean isApiAvailable() { return true; }
                @Override public boolean isPluginEnabled(Server s) { return true; }
                @Override public boolean isLoggedIn(Player p) { return p == player; }
            });
        assertEquals(AuthState.AUTHENTICATED, active.verify(player).state());
        assertEquals(AuthState.NOT_AUTHENTICATED, active.verify(onlinePlayer(server, "Other", PLAYER_UUID)).state());

        LoginSecurityAuthProvider throwing = new LoginSecurityAuthProvider(
            new LoginSecurityAuthProvider.LoginSecurityBridge() {
                @Override public boolean isApiAvailable() { return true; }
                @Override public boolean isPluginEnabled(Server s) { return true; }
                @Override public boolean isLoggedIn(Player p) { throw new RuntimeException("boom"); }
            });
        assertEquals(AuthState.UNKNOWN, throwing.verify(player).state());
    }

    @Test
    void sparkLoginRemainsUnsupportedAndFailsClosed() {
        Server server = mock(Server.class);
        Player player = onlinePlayer(server, "Steve", PLAYER_UUID);
        SparkLoginUnsupportedAuthProvider spark = new SparkLoginUnsupportedAuthProvider();

        assertThrows(IllegalStateException.class, () -> spark.validateStartup(server));
        AuthResult result = spark.verify(player);
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, result.state());
        assertFalse(spark.isAuthenticated(player));
    }

    @Test
    void autoRejectsAmbiguousMultipleProvidersAndRespectsPreferredProvider() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        when(server.getOnlineMode()).thenReturn(false);
        when(server.getPluginManager()).thenReturn(pm);
        Plugin nLogin = enabledPlugin();
        Plugin libre = enabledPlugin();
        when(pm.getPlugin("nLogin")).thenReturn(nLogin);
        when(pm.getPlugin("LibreLogin")).thenReturn(libre);

        AuthProviderRegistry registry = new AuthProviderRegistry(List.of(
            new AuthProviderRegistry.RegisteredProvider("nlogin", "nLogin", true, () -> new StubProvider("nlogin")),
            new AuthProviderRegistry.RegisteredProvider("librelogin", "LibreLogin", true, () -> new StubProvider("librelogin"))
        ));

        // Ambiguous -> fail closed!
        AutoAuthProvider ambiguous = new AutoAuthProvider(false, "AUTO", registry);
        ambiguous.validateStartup(server);
        assertFalse(ambiguous.isAvailable());
        assertEquals(AuthState.PROVIDER_UNAVAILABLE,
            ambiguous.verify(onlinePlayer(server, "Steve", PLAYER_UUID)).state());

        // Explicit preferredProvider -> selects nlogin
        AutoAuthProvider disambiguated = new AutoAuthProvider(false, "nlogin", registry);
        disambiguated.validateStartup(server);
        assertTrue(disambiguated.isAvailable());
        assertEquals("nlogin", disambiguated.resolvedProvider().getId());

        // Disabled in config -> only librelogin available
        AuthProviderRegistry oneDisabled = new AuthProviderRegistry(List.of(
            new AuthProviderRegistry.RegisteredProvider("nlogin", "nLogin", false, () -> new StubProvider("nlogin")),
            new AuthProviderRegistry.RegisteredProvider("librelogin", "LibreLogin", true, () -> new StubProvider("librelogin"))
        ));
        AutoAuthProvider single = new AutoAuthProvider(false, "AUTO", oneDisabled);
        single.validateStartup(server);
        assertTrue(single.isAvailable());
        assertEquals("librelogin", single.resolvedProvider().getId());
    }

    @Test
    void registryIgnoresDisabledOpeNLoginWhenNLoginIsEnabled() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        when(server.getOnlineMode()).thenReturn(false);
        when(server.getPluginManager()).thenReturn(pm);

        Plugin nLogin = enabledPlugin();
        Plugin disabledOpenLogin = mock(Plugin.class);
        when(disabledOpenLogin.isEnabled()).thenReturn(false);
        when(pm.getPlugin("nLogin")).thenReturn(nLogin);
        when(pm.getPlugin("OpeNLogin")).thenReturn(disabledOpenLogin);

        AuthProviderRegistry registry = new AuthProviderRegistry(List.of(
            new AuthProviderRegistry.RegisteredProvider("nlogin", "nLogin", true, () -> new StubProvider("nlogin")),
            new AuthProviderRegistry.RegisteredProvider("openlogin", "OpeNLogin", true, () -> new StubProvider("openlogin"))
        ));

        AutoAuthProvider auto = new AutoAuthProvider(false, "AUTO", registry);
        auto.validateStartup(server);
        assertTrue(auto.isAvailable());
        assertEquals("nlogin", auto.resolvedProvider().getId());
        assertTrue(auto.diagnostics().stream().anyMatch(d -> d.contains("openlogin: DISABLED")));
    }

    private static Plugin enabledPlugin() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        return plugin;
    }

    private static Player onlinePlayer(Server server, String name, UUID uuid) {
        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        when(player.getServer()).thenReturn(server);
        when(player.getName()).thenReturn(name);
        when(player.getUniqueId()).thenReturn(uuid);
        return player;
    }

    private record StubProvider(String id) implements PlayerAuthProvider {
        @Override public String getId() { return id; }
        @Override public String getProviderName() { return id.toUpperCase(); }
        @Override public AuthResult verify(Player player) { return AuthResult.authenticated(player.getUniqueId()); }
    }
}
