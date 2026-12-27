package com.minebridge.linkedplayer.minecraft;

import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditEvents;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Cancels active pending linking attempts when a player disconnects or logs
 * out of AuthMeReloaded, preventing session-takeover or stale-code races.
 */
public final class AuthMeSessionListener implements Listener {
    private static final String AUTHME_LOGOUT_EVENT = "fr.xephi.authme.events.LogoutEvent";

    private final JavaPlugin plugin;
    private final LinkingService linkingService;
    private final AuditLogger auditLogger;

    public AuthMeSessionListener(JavaPlugin plugin, LinkingService linkingService) {
        this(plugin, linkingService, AuditLogger.NOOP);
    }

    public AuthMeSessionListener(
            JavaPlugin plugin,
            LinkingService linkingService,
            AuditLogger auditLogger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.linkingService = Objects.requireNonNull(linkingService, "linkingService");
        this.auditLogger = auditLogger == null ? AuditLogger.NOOP : auditLogger;
    }

    @SuppressWarnings("unchecked")
    public void register() {
        PluginManager pm = plugin.getServer().getPluginManager();
        if (pm == null) {
            return;
        }
        pm.registerEvents(this, plugin);
        try {
            Class<?> rawClass = Class.forName(AUTHME_LOGOUT_EVENT);
            if (Event.class.isAssignableFrom(rawClass)) {
                Class<? extends Event> logoutEventClass = (Class<? extends Event>) rawClass;
                Method getPlayerMethod = logoutEventClass.getMethod("getPlayer");
                pm.registerEvent(
                    logoutEventClass,
                    this,
                    EventPriority.MONITOR,
                    (listener, event) -> {
                        if (!logoutEventClass.isInstance(event)) {
                            return;
                        }
                        try {
                            Object result = getPlayerMethod.invoke(event);
                            if (result instanceof Player player) {
                                onAuthMeLogout(player);
                            }
                        } catch (ReflectiveOperationException e) {
                            plugin.getLogger().log(Level.WARNING,
                                "Failed to inspect AuthMe LogoutEvent", e);
                        }
                    },
                    plugin,
                    true);
            }
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            // AuthMeReloaded is not installed; PlayerQuitEvent still cleans up on disconnect.
        }
    }

    public void unregister() {
        HandlerList.unregisterAll(this);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (event != null) {
            cancelPendingFor(event.getPlayer(), "player-disconnect");
        }
    }

    void onAuthMeLogout(Player player) {
        cancelPendingFor(player, "authme-logout");
    }

    private void cancelPendingFor(Player player, String reason) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUniqueId();
        if (uuid == null) {
            return;
        }
        linkingService.cancelActiveByMinecraft(uuid).whenComplete((cancelled, failure) -> {
            if (failure != null) {
                plugin.getLogger().log(Level.WARNING,
                    "Could not cancel pending linking attempt on logout for UUID " + uuid,
                    failure);
                return;
            }
            if (cancelled != null && cancelled > 0) {
                try {
                    auditLogger.record(new AuditEvent(
                        AuditEvents.LINK_CANCELLED,
                        AuditEvent.SUCCESS,
                        null,
                        uuid.toString(),
                        "SYSTEM",
                        reason,
                        "cancelled=" + cancelled,
                        Instant.now()));
                } catch (RuntimeException auditFailure) {
                    plugin.getLogger().log(Level.WARNING,
                        "Failed to record logout cancellation audit event", auditFailure);
                }
            }
        });
    }
}
