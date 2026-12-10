package com.minebridge.linkedplayer.domain;

import java.util.Optional;

/**
 * Normalizes and validates user-entered six-digit numeric linking codes.
 * Whitespace and hyphens are ignored; every other character must be a digit
 * and the result must be exactly six digits (leading zeroes significant).
 */
public final class CodeNormalizer {
    private static final int CODE_LENGTH = 6;

    private CodeNormalizer() {
    }

    public static Optional<String> normalize(String rawCode) {
        if (rawCode == null) {
            return Optional.empty();
        }
        StringBuilder normalized = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < rawCode.length(); i++) {
            char c = rawCode.charAt(i);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            if (c < '0' || c > '9') {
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
