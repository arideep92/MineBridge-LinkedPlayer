package com.minebridge.linkedplayer.security;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinkingCodeGeneratorTest {
    private static final Pattern CODE =
        Pattern.compile("[0-9ABCDEFGHJKMNPQRSTVWXYZ]{12}");

    @Test
    void generatesTwelveCrockfordCharacters() {
        LinkingCodeGenerator generator = new LinkingCodeGenerator();
        for (int i = 0; i < 1000; i++) {
            assertTrue(CODE.matcher(generator.generate()).matches());
        }
    }

    @Test
    void rejectionSamplingRejectsValuesAtOrAboveLimit() {
        Deque<Long> values = new ArrayDeque<>();
        values.addLast(1L << 60);
        values.addLast(Long.MAX_VALUE);
        values.addLast(31L);
        SecureRandom random = new SecureRandom() {
            @Override
            public long nextLong() {
                return values.removeFirst();
            }
        };

        LinkingCodeGenerator generator = new LinkingCodeGenerator(random);
        assertEquals(31, generator.next60Bits());
        assertEquals(1L << 60, LinkingCodeGenerator.acceptLimitForTesting());
    }
}
