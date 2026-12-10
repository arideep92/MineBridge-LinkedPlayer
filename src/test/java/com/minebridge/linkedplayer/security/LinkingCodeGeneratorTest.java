package com.minebridge.linkedplayer.security;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkingCodeGeneratorTest {
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");

    @Test
    void generatesSixNumericDigits() {
        LinkingCodeGenerator generator = new LinkingCodeGenerator();
        for (int i = 0; i < 1000; i++) {
            assertTrue(CODE.matcher(generator.generate()).matches());
        }
    }

    @Test
    void preservesLeadingZeroesFromSecureRandomValue() {
        SecureRandom random = new SecureRandom() {
            @Override
            public int nextInt(int bound) {
                assertEquals(1_000_000, bound);
                return 42;
            }
        };
        assertEquals("000042", new LinkingCodeGenerator(random).generate());
    }
}
