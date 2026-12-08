package com.minebridge.linkedplayer.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LinkedPlayerConfigTest {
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
    }
}
