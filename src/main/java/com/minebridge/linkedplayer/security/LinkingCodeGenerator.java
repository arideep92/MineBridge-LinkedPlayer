package com.minebridge.linkedplayer.security;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

public final class LinkingCodeGenerator {
    private static final char[] ALPHABET =
        "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final long SAMPLE_SPACE = 1L << 60;

    private final SecureRandom secureRandom;

    public LinkingCodeGenerator() {
        this(new SecureRandom());
    }

    public LinkingCodeGenerator(SecureRandom secureRandom) {
        this.secureRandom = Objects.requireNonNull(secureRandom, "secureRandom");
    }

    public String generate() {
        char[] chars = new char[12];
        long value = next60Bits();
        for (int i = chars.length - 1; i >= 0; i--) {
            chars[i] = ALPHABET[(int) (value & 31L)];
            value >>>= 5;
        }
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] == '\0') {
                throw new IllegalStateException("Incomplete linking-code sample");
            }
        }
        String code = new String(chars);
        Arrays.fill(chars, '\0');
        return code;
    }

    long next60Bits() {
        while (true) {
            long candidate = secureRandom.nextLong() & Long.MAX_VALUE;
            if (candidate < SAMPLE_SPACE) {
                return candidate;
            }
        }
    }

    static long acceptLimitForTesting() {
        return SAMPLE_SPACE;
    }
}
