package com.minebridge.linkedplayer.security;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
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
        return loadOrCreate(path, HmacSecretFile::protectOwnerOnly);
    }

    static HmacSecretFile loadOrCreate(Path path, PermissionSetter permissionSetter)
        throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("Secret path must not be null");
        }
        if (Files.isSymbolicLink(path)) {
            throw new IOException("HMAC secret file must not be a symbolic link");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                createNew(path, permissionSetter);
            } catch (java.nio.file.FileAlreadyExistsException concurrentCreator) {
                // Another creator installed a complete file before the no-replace move.
            }
        }

        if (Files.isSymbolicLink(path)) {
            throw new IOException("HMAC secret file must not be a symbolic link");
        }
        permissionSetter.protect(path);
        byte[] encoded;
        try {
            encoded = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new IOException("Unable to read HMAC secret file: " + path, e);
        }

        if (encoded.length != SECRET_BYTES + 8
            || !new String(encoded, 0, 8, StandardCharsets.US_ASCII).equals("MBLPKEY1")) {
            java.util.Arrays.fill(encoded, (byte) 0);
            throw new IOException("Invalid HMAC secret file format: " + path);
        }

        byte[] secret = new byte[SECRET_BYTES];
        System.arraycopy(encoded, 8, secret, 0, SECRET_BYTES);
        java.util.Arrays.fill(encoded, (byte) 0);
        try {
            return new HmacSecretFile(secret);
        } finally {
            java.util.Arrays.fill(secret, (byte) 0);
        }
    }

    private static void createNew(Path path, PermissionSetter permissionSetter)
        throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        Files.createDirectories(parent);

        byte[] secret = new byte[SECRET_BYTES];
        new SecureRandom().nextBytes(secret);
        byte[] content = ByteBuffer.allocate(SECRET_BYTES + 8)
            .put("MBLPKEY1".getBytes(StandardCharsets.US_ASCII))
            .put(secret)
            .array();

        String prefix = path.getFileName().toString();
        while (prefix.length() < 3) {
            prefix += "_";
        }
        Path temporary = Files.createTempFile(parent, prefix, ".tmp");
        try {
            permissionSetter.protect(temporary);
            try (FileChannel channel = FileChannel.open(
                temporary,
                Set.of(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, path);
        } finally {
            Files.deleteIfExists(temporary);
            java.util.Arrays.fill(secret, (byte) 0);
            java.util.Arrays.fill(content, (byte) 0);
        }
    }

    private static void protectOwnerOnly(Path path) throws IOException {
        try {
            PosixFileAttributeView view =
                Files.getFileAttributeView(path, PosixFileAttributeView.class);
            if (view != null) {
                Set<PosixFilePermission> ownerOnly =
                    PosixFilePermissions.fromString("rw-------");
                view.setPermissions(ownerOnly);
                if (!view.readAttributes().permissions().equals(ownerOnly)) {
                    throw new IOException(
                        "Could not verify owner-only HMAC secret permissions: " + path);
                }
                return;
            }
            AclFileAttributeView aclView =
                Files.getFileAttributeView(path, AclFileAttributeView.class);
            if (aclView == null) {
                throw new IOException(
                    "Filesystem provides no supported owner-only permission mechanism: " + path);
            }
            UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
            AclEntry ownerEntry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.of(
                    AclEntryPermission.READ_DATA,
                    AclEntryPermission.WRITE_DATA,
                    AclEntryPermission.APPEND_DATA,
                    AclEntryPermission.READ_NAMED_ATTRS,
                    AclEntryPermission.WRITE_NAMED_ATTRS,
                    AclEntryPermission.READ_ATTRIBUTES,
                    AclEntryPermission.WRITE_ATTRIBUTES,
                    AclEntryPermission.DELETE,
                    AclEntryPermission.READ_ACL,
                    AclEntryPermission.WRITE_ACL,
                    AclEntryPermission.SYNCHRONIZE))
                .setFlags(EnumSet.noneOf(AclEntryFlag.class))
                .build();
            aclView.setAcl(List.of(ownerEntry));
            if (!aclView.getAcl().equals(List.of(ownerEntry))) {
                throw new IOException(
                    "Could not verify owner-only HMAC secret ACL: " + path);
            }
        } catch (UnsupportedOperationException | SecurityException e) {
            throw new IOException(
                "Could not establish owner-only HMAC secret permissions: " + path, e);
        }
    }

    @FunctionalInterface
    interface PermissionSetter {
        void protect(Path path) throws IOException;
    }
}
