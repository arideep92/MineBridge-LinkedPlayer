package com.minebridge.linkedplayer.auth;

import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Trusts the player UUID provided by an authenticated proxy (e.g. Velocity
 * modern forwarding) when {@code security.require-online-mode=false} and
 * {@code auth.mode=TRUSTED_PROXY} are explicitly configured.
 */
public final class TrustedProxyAuthProvider implements PlayerAuthProvider {
    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        UUID uuid = player.getUniqueId();
        if (uuid == null || (uuid.getMostSignificantBits() == 0L && uuid.getLeastSignificantBits() == 0L)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        return AuthResult.authenticated(uuid);
    }
}
