package com.smart.mcp;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

public class WorkBuddyAuthorizationCodesCheck {
    public static void main(String[] args) {
        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        String challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
        String redirect = "workbuddy://local/callback";
        var clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        var codes = new WorkBuddyAuthorizationCodes(clock);
        String code = codes.issue("client", redirect, challenge, "grant");
        require(codes.redeem(code, "wrong-client", redirect, verifier).isEmpty());
        require(codes.redeem(code, "client", redirect + "/wrong", verifier).isEmpty());
        require(codes.redeem(code, "client", redirect, "a".repeat(43)).isEmpty());
        require(codes.redeem(code, "client", redirect, verifier).orElseThrow().equals("grant"));
        require(codes.redeem(code, "client", redirect, verifier).isEmpty());

        String concurrentCode = codes.issue("client", redirect, challenge, "grant");
        long redeemed = IntStream.range(0, 16).parallel()
                .filter(attempt -> codes.redeem(concurrentCode, "client", redirect, verifier).isPresent())
                .count();
        require(redeemed == 1);

        var now = new AtomicReference<>(Instant.EPOCH);
        var expiringCodes = new WorkBuddyAuthorizationCodes(new Clock() {
            @Override public Instant instant() { return now.get(); }
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) {
                return Clock.fixed(instant(), zone);
            }
        });
        String expiringCode = expiringCodes.issue("client", redirect, challenge, "grant");
        now.set(Instant.EPOCH.plusSeconds(120));
        require(expiringCodes.redeem(expiringCode, "client", redirect, verifier).isEmpty());
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError("Unexpected authorization code result");
        }
    }
}
