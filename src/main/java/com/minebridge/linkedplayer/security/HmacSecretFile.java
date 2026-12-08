package com.minebridge.linkedplayer.security;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.Set;

public final class HmacSecretFile {
    private static final int SECRET_BYTES = 32;
    private final byte[] secret;

    private HmacSecretFile(byte[] secret) {
        this.secret = secret.clone();
    }

    public byte[] secret() {
        return secret.clone();
    }

    public static HmacSecretFile loadOrCreate(Path path) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("Secret path must not be null");
        }
        if (!Files.exists(path)) {
            createNew(path);
        }

        byte[] encoded;
        try {
            encoded = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new IOException("Unable to read HMAC secret file: " + path, e);
        }

        if (encoded.length != SECRET_BYTES + 8
            || !new String(encoded, 0, 8, StandardCharsets.US_ASCII).equals("MBLPKEY1")) {
            throw new IOException("Invalid HMAC secret file format: " + path);
        }

        byte[] secret = new byte[SECRET_BYTES];
        System.arraycopy(encoded, 8, secret, 0, SECRET_BYTES);
        applyOwnerOnlyPermissions(path);
        return new HmacSecretFile(secret);
    }

    private static void createNew(Path path) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        byte[] secret = new byte[SECRET_BYTES];
        new SecureRandom().nextBytes(secret);
        byte[] content = ByteBuffer.allocate(SECRET_BYTES + 8)
            .put("MBLPKEY1".getBytes(StandardCharsets.US_ASCII))
            .put(secret)
            .array();

        Path temporary = Files.createTempFile(
            parent, path.getFileName().toString(), ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(
                temporary,
                Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
                channel.write(ByteBuffer.wrap(content));
                channel.force(true);
            }
            applyOwnerOnlyPermissions(temporary);
            Files.move(temporary, path);
        } finally {
            Files.deleteIfExists(temporary);
            java.util.Arrays.fill(secret, (byte) 0);
            java.util.Arrays.fill(content, (byte) 0);
        }
    }

    private static void applyOwnerOnlyPermissions(Path path) {
        try {
            java.nio.file.attribute.PosixFileAttributeView view =
                Files.getFileAttributeView(
                    path, java.nio.file.attribute.PosixFileAttributeView.class);
            if (view != null) {
                view.setPermissions(java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------"));
            }
        } catch (UnsupportedOperationException | IOException | SecurityException ignored) {
            // POSIX permissions are not supported or cannot be changed on this OS/filesystem.
        }
    }
}
