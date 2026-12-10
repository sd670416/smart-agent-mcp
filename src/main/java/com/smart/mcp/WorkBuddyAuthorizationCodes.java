package com.smart.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

final class WorkBuddyAuthorizationCodes {
    private static final Pattern CHALLENGE = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern VERIFIER = Pattern.compile("[A-Za-z0-9._~-]{43,128}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Clock clock;
    private final Map<String, Grant> grants = new HashMap<>();

    WorkBuddyAuthorizationCodes(Clock clock) {
        this.clock = clock;
    }

    synchronized String issue(String client, String redirect, String challenge, String grant) {
        if (challenge == null || !CHALLENGE.matcher(challenge).matches()) {
            throw new IllegalArgumentException("An S256 challenge is required");
        }
        Instant now = clock.instant();
        grants.values().removeIf(value -> !value.expiresAt().isAfter(now));
        if (grants.size() >= 4096) {
            throw new IllegalStateException("Too many pending authorization codes");
        }
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        grants.put(code, new Grant(client, redirect, challenge, grant, now.plusSeconds(120)));
        return code;
    }

    synchronized Optional<String> redeem(String code, String client, String redirect, String verifier) {
        Grant grant = grants.get(code);
        if (grant == null || !grant.expiresAt().isAfter(clock.instant())
                || !grant.client().equals(client) || !grant.redirect().equals(redirect)
                || verifier == null || !VERIFIER.matcher(verifier).matches()
                || !MessageDigest.isEqual(grant.challenge().getBytes(StandardCharsets.US_ASCII), digest(verifier))) {
            return Optional.empty();
        }
        grants.remove(code);
        return Optional.of(grant.value());
    }

    private static byte[] digest(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encode(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private record Grant(String client, String redirect, String challenge, String value, Instant expiresAt) {}
}
