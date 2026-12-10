package com.minebridge.linkedplayer.security;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.Objects;

/**
 * Generates exactly six-digit numeric linking codes using {@link SecureRandom}.
 *
 * <p>The raw code is only ever returned to the requesting player (private
 * Minecraft chat) and is never persisted: storage keeps only its
 * HMAC-SHA256 digest. Six digits have a limited search space, so brute-force
 * protection relies on short expiry plus strict per-user/per-code attempt
 * limits enforced by the linking service and repository.
 */
public final class LinkingCodeGenerator {
    public static final int CODE_SPACE = 1_000_000;

    private final SecureRandom secureRandom;

    public LinkingCodeGenerator() {
        this(new SecureRandom());
    }

    public LinkingCodeGenerator(SecureRandom secureRandom) {
        this.secureRandom = Objects.requireNonNull(secureRandom, "secureRandom");
    }

    public String generate() {
        int value = secureRandom.nextInt(CODE_SPACE);
        return String.format(Locale.ROOT, "%06d", value);
    }
}
