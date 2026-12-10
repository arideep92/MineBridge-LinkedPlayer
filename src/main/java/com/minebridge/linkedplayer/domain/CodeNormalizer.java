package com.minebridge.linkedplayer.domain;

import java.util.Locale;
import java.util.Optional;

/**
 * Normalizes and validates user-entered Crockford Base32 linking codes.
 */
public final class CodeNormalizer {
    private static final int CODE_LENGTH = 12;
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    private CodeNormalizer() {
    }

    /**
     * Normalizes a raw user-entered linking code.
     *
     * <p>Whitespace and hyphens are stripped, characters are uppercased, and
     * Crockford lookalikes ({@code O -> 0}, {@code I -> 1}, {@code L -> 1}) are
     * mapped before validating length and alphabet membership.
     *
     * @param rawCode the raw input string
     * @return the normalized 12-character code, or empty if invalid
     */
    public static Optional<String> normalize(String rawCode) {
        if (rawCode == null) {
            return Optional.empty();
        }
        StringBuilder normalized = new StringBuilder(CODE_LENGTH);
        String upper = rawCode.trim().toUpperCase(Locale.ROOT);
        for (int i = 0; i < upper.length(); i++) {
            char c = upper.charAt(i);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            if (c == 'O') {
                c = '0';
            } else if (c == 'I' || c == 'L') {
                c = '1';
            }
            if (ALPHABET.indexOf(c) < 0) {
                return Optional.empty();
            }
            if (normalized.length() >= CODE_LENGTH) {
                return Optional.empty();
            }
            normalized.append(c);
        }
        if (normalized.length() != CODE_LENGTH) {
            return Optional.empty();
        }
        return Optional.of(normalized.toString());
    }
}
