package com.minebridge.linkedplayer.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;

public final class HmacDigestService {
    private final byte[] secret;

    public HmacDigestService(byte[] secret) {
        Objects.requireNonNull(secret, "secret");
        if (secret.length < 32) {
            throw new IllegalArgumentException("HMAC secret must be at least 32 bytes");
        }
        this.secret = secret.clone();
        Arrays.fill(secret, (byte) 0);
    }

    public byte[] digest(String linkingCode) {
        Objects.requireNonNull(linkingCode, "linkingCode");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.clone(), "HmacSHA256"));
            return mac.doFinal(linkingCode.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to calculate linking-code HMAC", e);
        }
    }

    public boolean isEqual(byte[] expected, byte[] actual) {
        return MessageDigest.isEqual(expected, actual);
    }

}
