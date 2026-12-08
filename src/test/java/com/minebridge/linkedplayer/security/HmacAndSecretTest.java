package com.minebridge.linkedplayer.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HmacAndSecretTest {
    @TempDir
    Path tempDir;

    @Test
    void hmacIsDeterministicAndComparisonIsConstantTimeCompatible() {
        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 7);
        HmacDigestService service = new HmacDigestService(secret);

        byte[] first = service.digest("0123456789AB");
        byte[] second = service.digest("0123456789AB");
        assertArrayEquals(first, second);
        assertTrue(service.isEqual(first, second));
        assertFalse(service.isEqual(first, service.digest("0123456789AC")));
    }

    @Test
    void secretFileIsCreatedAndLoaded() throws Exception {
        Path secretPath = tempDir.resolve("hmac.key");
        HmacSecretFile created = HmacSecretFile.loadOrCreate(secretPath);
        assertTrue(Files.exists(secretPath));
        assertEqualsByteLength(created.secret(), 32);

        HmacSecretFile loaded = HmacSecretFile.loadOrCreate(secretPath);
        assertArrayEquals(created.secret(), loaded.secret());
    }

    @Test
    void missingOrInvalidSecretHandling() throws Exception {
        Path invalid = tempDir.resolve("invalid.key");
        Files.writeString(invalid, "not-a-valid-secret");
        assertThrows(java.io.IOException.class,
            () -> HmacSecretFile.loadOrCreate(invalid));
    }

    private static void assertEqualsByteLength(byte[] value, int length) {
        assertTrue(value.length == length);
    }
}
