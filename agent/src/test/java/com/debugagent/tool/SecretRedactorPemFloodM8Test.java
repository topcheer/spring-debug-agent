package com.debugagent.tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 rule R, PEM flood: the block regex
 * {@code -----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----} scanned to
 * the end of the text from every BEGIN header that has no END, so a text made of BEGIN headers cost
 * O(n^2): 422 ms for 50,000 characters and 1,677 ms for 100,000 (3.97x) on the leader's shapes.json
 * {@code pem_flood}. The scanner that replaced the two PEM regexes must be linear and must produce
 * exactly their output (R4): a BEGIN takes the nearest END after it, a BEGIN without an END takes the
 * rest of the text.
 */
class SecretRedactorPemFloodM8Test {

    /** The two PEM regexes SecretRedactor used before M8, kept here as the reference. */
    private static final Pattern REFERENCE_BLOCK = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern REFERENCE_TRUNCATED = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*");

    private static final String HEADER = "-----BEGIN PRIVATE KEY-----\n";

    /** The shapes.json pem_flood shape: the header repeated and cut to exactly {@code n} characters. */
    private static String flood(int n) {
        StringBuilder sb = new StringBuilder(n + HEADER.length());
        while (sb.length() < n) {
            sb.append(HEADER);
        }
        return sb.substring(0, n);
    }

    /** 2000 BEGIN headers padded to 128 characters per line (exactly 256,000 characters). */
    private static String paddedFlood(int lines) {
        String line = "-----BEGIN PRIVATE KEY-----" + "A".repeat(100) + "\n";
        return line.repeat(lines);
    }

    /** Milliseconds of the warm run (minimum of {@code runs} measurements after one warm-up call). */
    private static double millis(String s, int runs) {
        SecretRedactor.redactString(s);
        long best = Long.MAX_VALUE;
        for (int i = 0; i < runs; i++) {
            long t0 = System.nanoTime();
            SecretRedactor.redactString(s);
            best = Math.min(best, System.nanoTime() - t0);
        }
        return best / 1e6;
    }

    @Test
    void R_pemFloodOf2000HeadersRedactsWithin200msAndGrowsLinearly() {
        String twoThousand = paddedFlood(2000);
        assertEquals(256_000, twoThousand.length());
        String fourThousand = paddedFlood(4000);
        String out = SecretRedactor.redactString(twoThousand);
        assertEquals(SecretRedactor.REDACTED, out, "a BEGIN without an END takes the rest of the text");

        double small = millis(twoThousand, 3);
        double large = millis(fourThousand, 3);
        assertTrue(small <= 200.0, "R: 2000 BEGIN headers (" + twoThousand.length() + " chars) took " + small + " ms (bar 200 ms)");
        assertTrue(large <= 3.0 * small,
                "R: doubling the flood must not cost more than 3x: " + small + " ms -> " + large + " ms");
    }

    @Test
    void R_pemFloodShapeOfShapesJsonStaysWithinTheBar() {
        double fifty = millis(flood(50_000), 3);
        double hundred = millis(flood(100_000), 3);
        assertTrue(fifty <= 200.0, "pem_flood 50000 took " + fifty + " ms");
        assertTrue(hundred <= 200.0, "pem_flood 100000 took " + hundred + " ms");
        assertTrue(hundred <= 3.0 * fifty, "pem_flood doubling: " + fifty + " ms -> " + hundred + " ms");
    }

    @Test
    void R4_pemScannerMatchesTheRegexesItReplaced() {
        List<String> samples = List.of(
                "",
                "no pem here",
                "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n",
                "-----BEGIN RSA PRIVATE KEY-----\nabc\n-----END RSA PRIVATE KEY-----",
                "-----BEGIN PRIVATE KEY-----\nabc",
                "a -----BEGIN EC PRIVATE KEY----- x y -----END EC PRIVATE KEY----- b",
                "-----BEGIN PRIVATE KEY----- x -----BEGIN PRIVATE KEY----- y -----END PRIVATE KEY----- z",
                "-----BEGIN PRIVATE KEY----- x -----END PRIVATE KEY----- y -----BEGIN PRIVATE KEY----- z",
                "-----BEGIN END PRIVATE KEY-----\n-----END BEGIN PRIVATE KEY-----",
                "-----BEGIN abc PRIVATE KEY----- x -----END PRIVATE KEY-----",
                "-----BEGIN PRIVATE KEY----- x -----END abc PRIVATE KEY----- y -----END PRIVATE KEY-----",
                "-----BEGINPRIVATE KEY-----",
                "-----BEGIN  PRIVATE KEY-----",
                "-----BEGIN PRIVATEPRIVATE KEY-----",
                "-----BEGIN PRIVATE KEY----- -----END PRIVATE KEY-----",
                "-----BEGIN A1 PRIVATE KEY----- x -----END A1 PRIVATE KEY-----",
                "-----BEGIN PRIVATE KEY----",
                "-----BEGIN PRIVATE KEY-----\n-----END PRIVATE KEY----\n",
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\nMIIF...\n-----END ENCRYPTED PRIVATE KEY-----\ntail",
                "-----BEGIN PRIVATE KEY-----",
                "-----END PRIVATE KEY-----",
                "-----BEGIN PRIVATE KEY-----a-----END PRIVATE KEY-----b-----BEGIN PRIVATE KEY-----c",
                "-----BEGIN PRIVATE KEY-----\r\n\r\n-----END PRIVATE KEY-----",
                "-----BEGIN x PRIVATE KEY-----",
                "-----BEGIN PRIVATE KEY----------END PRIVATE KEY-----"
        );
        for (String s : samples) {
            assertEquals(referencePem(s), SecretRedactor.redactString(s), "pem sample: " + s);
        }
        Random random = new Random(20261216L);
        String[] fragments = {"-----BEGIN ", "-----END ", "PRIVATE KEY-----", "RSA ", "PRIVATE", "KEY", " ", "\n",
                "A", "1", "abc", "-", "-----", "ENCRYPTED ", "x", "KEY-----"};
        for (int i = 0; i < 6000; i++) {
            StringBuilder sb = new StringBuilder();
            int pieces = random.nextInt(12);
            for (int j = 0; j < pieces; j++) {
                sb.append(fragments[random.nextInt(fragments.length)]);
            }
            String s = sb.toString();
            assertEquals(referencePem(s), SecretRedactor.redactString(s), "pem random sample: " + s);
        }
    }

    private static String referencePem(String s) {
        if (!s.contains("PRIVATE KEY-----")) {
            return s;
        }
        return REFERENCE_TRUNCATED.matcher(REFERENCE_BLOCK.matcher(s).replaceAll(SecretRedactor.REDACTED))
                .replaceAll(SecretRedactor.REDACTED);
    }
}
