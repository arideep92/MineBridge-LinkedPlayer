package com.minebridge.linkedplayer.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LinkedPlayerConfigTest {
    @Test
    void roleAndBanSyncDefaultsAreDisabledAndValidated() {
        LinkedPlayerConfig config = new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 5000, "hmac.key");
        assertEquals(false, config.roleSyncEnabled());
        assertEquals(false, config.banSyncEnabled());
        assertEquals(false, config.banSyncAutoUnban());
        assertEquals(90, config.auditRetentionDays());
        assertEquals(5, config.discordCodeEntryPerMinute());
        assertEquals(3, config.maxFailedEntriesPerCode());

        // Enabled role sync without guild/role ids is rejected.
        assertThrows(IllegalArgumentException.class, () -> new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.PREMIUM, 300, 300, "linkedplayer.redeem", "linkedplayer.status",
            "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, true, "", "", true, 3, 90, false, "", false));
        // Invalid snowflake rejected even when disabled.
        assertThrows(IllegalArgumentException.class, () -> new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.PREMIUM, 300, 300, "linkedplayer.redeem", "linkedplayer.status",
            "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "not-a-snowflake", "", true, 3, 90, false, "", false));
        // Enabled ban sync without guild id rejected.
        assertThrows(IllegalArgumentException.class, () -> new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.PREMIUM, 300, 300, "linkedplayer.redeem", "linkedplayer.status",
            "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "", "", true, 3, 90, true, "", false));
        // Valid enabled configuration accepted.
        LinkedPlayerConfig enabled = new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.PREMIUM, 300, 300, "linkedplayer.redeem", "linkedplayer.status",
            "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, true, "100000000000000001", "100000000000000002", true, 3, 90,
            true, "100000000000000001", false);
        assertEquals(true, enabled.roleSyncEnabled());
        assertEquals(true, enabled.banSyncEnabled());
    }

    @Test
    void validatesDefaultsAndRejectsInvalidRelativePaths() {
        LinkedPlayerConfig config = new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 5000, "hmac.key");
        assertEquals(300, config.codeLifetimeSeconds());

        assertThrows(IllegalArgumentException.class,
            () -> new LinkedPlayerConfig(
                true, 0, 300, "linked-player.db", 5000, "hmac.key"));
        assertThrows(IllegalArgumentException.class,
            () -> new LinkedPlayerConfig(
                true, 300, 300, "../linked-player.db", 5000, "hmac.key"));

        // Auth mode / online-mode coherence
        assertThrows(IllegalArgumentException.class, () -> new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.TRUSTED_PROXY, 300, 300, "linkedplayer.redeem",
            "linkedplayer.status", "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "", "", true, 3, 90, false, "", false));
        assertThrows(IllegalArgumentException.class, () -> new LinkedPlayerConfig(
            false, LinkedPlayerConfig.AuthMode.PREMIUM, 300, 300, "linkedplayer.redeem",
            "linkedplayer.status", "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "", "", true, 3, 90, false, "", false));
        assertThrows(IllegalArgumentException.class, () -> new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.AUTHME, 300, 300, "linkedplayer.redeem",
            "linkedplayer.status", "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "", "", true, 3, 90, false, "", false));

        LinkedPlayerConfig authMeCfg = new LinkedPlayerConfig(
            false, LinkedPlayerConfig.AuthMode.AUTHME, 300, 300, "linkedplayer.redeem",
            "linkedplayer.status", "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "", "", true, 3, 90, false, "", false);
        assertEquals(LinkedPlayerConfig.AuthMode.AUTHME, authMeCfg.authMode());

        LinkedPlayerConfig autoCfg = new LinkedPlayerConfig(
            false, LinkedPlayerConfig.AuthMode.AUTO, 300, 300, "linkedplayer.redeem",
            "linkedplayer.status", "linkedplayer.unlink", 5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5, false, "", "", true, 3, 90, false, "", false);
        assertEquals(LinkedPlayerConfig.AuthMode.AUTO, autoCfg.authMode());
    }
}
