package com.minebridge.linkedplayer.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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

    @Test
    void existingSecretIsPreserved() throws Exception {
        Path secretPath = tempDir.resolve("preserved.key");
        byte[] expected = HmacSecretFile.loadOrCreate(secretPath).secret();
        byte[] fileBefore = Files.readAllBytes(secretPath);

        HmacSecretFile loaded =
            HmacSecretFile.loadOrCreate(secretPath, ignored -> { });

        assertArrayEquals(expected, loaded.secret());
        assertArrayEquals(fileBefore, Files.readAllBytes(secretPath));
    }

    @Test
    void permissionFailurePreventsSecretCreationOrLoading() throws Exception {
        Path newSecret = tempDir.resolve("permission-fail.key");
        assertThrows(java.io.IOException.class, () ->
            HmacSecretFile.loadOrCreate(newSecret,
                ignored -> { throw new java.io.IOException("permission denied"); }));
        assertFalse(Files.exists(newSecret));

        Path existingSecret = tempDir.resolve("existing-permission-fail.key");
        HmacSecretFile.loadOrCreate(existingSecret);
        assertThrows(java.io.IOException.class, () ->
            HmacSecretFile.loadOrCreate(existingSecret,
                ignored -> { throw new java.io.IOException("permission denied"); }));
    }

    @Test
    void concurrentSecretCreationDoesNotOverwriteTheWinningSecret() throws Exception {
        Path secretPath = tempDir.resolve("concurrent.key");
        var creators = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var first = creators.submit(() -> {
                start.await();
                return HmacSecretFile.loadOrCreate(secretPath).secret();
            });
            var second = creators.submit(() -> {
                start.await();
                return HmacSecretFile.loadOrCreate(secretPath).secret();
            });
            start.countDown();
            assertArrayEquals(first.get(2, TimeUnit.SECONDS),
                second.get(2, TimeUnit.SECONDS));
        } finally {
            creators.shutdownNow();
        }
    }

    private static void assertEqualsByteLength(byte[] value, int length) {
        assertTrue(value.length == length);
    }
}
