package com.debugagent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 rule R: {@link SecretRedactor#redactJsonNode} was quadratic on a single long string because the
 * URL-userinfo regex scanned the run of scheme characters to its end from every start position
 * (about 0.7 s for 15,000 characters, 8 s for 50,000). The scanners that replaced the regexes must be
 * linear on the R2 inputs and must produce exactly the regexes' output (R4: the M3 contract is unchanged).
 */
class SecretRedactorLongStringM8Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The regex SecretRedactor used before M8, kept here as the reference for the scanner. */
    private static final Pattern REFERENCE_URL_USERINFO = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\\s:@?#]+):([^/\\s@?#]+)@");
    /**
     * The shared reference pattern of docs/design/probes/m8/jwt-vectors.json (rule revised on 2026-12-14:
     * every further dot-separated segment belongs to the token; later segments may be empty or short;
     * a letter, digit or underscore next to the token blocks it, a hyphen or dot does not). The M8
     * scanner implements exactly this.
     */
    private static final Pattern REFERENCE_JWT = Pattern.compile(
            "(?<![A-Za-z0-9_])eyJ[A-Za-z0-9_-]{4,}(?:\\.[A-Za-z0-9_-]*){2,}(?![A-Za-z0-9_])");

    /** R2 L3: JWT-shaped, about 15,166 characters. */
    private static String l3Value() {
        return "eyJhbGciOiJIUzI1NiJ9." + "AbCdEfGh12".repeat(1500) + "." + "Zx9Yy8Xx7Ww6".repeat(12);
    }

    /** R2 A: input A of docs/design/probes/m6/perf.md (2000 rows, about 240,000 characters). */
    private static Map<String, Object> inputA() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", i);
            row.put("p", "x".repeat(100));
            rows.add(row);
        }
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("rows", rows);
        return a;
    }

    private static Map<String, String> r2Inputs() throws Exception {
        Map<String, Object> l1 = Map.of("pad", "x".repeat(15000));
        Map<String, Object> l2 = Map.of("pad", "x".repeat(50000));
        Map<String, Object> l3 = Map.of("pad", l3Value());
        Map<String, String> json = new LinkedHashMap<>();
        json.put("L1", MAPPER.writeValueAsString(l1));
        json.put("L2", MAPPER.writeValueAsString(l2));
        json.put("L3", MAPPER.writeValueAsString(l3));
        json.put("A", MAPPER.writeValueAsString(inputA()));
        return json;
    }

    /** Milliseconds of the warm run (minimum of {@code runs} measurements after one warm-up call). */
    private static double millis(String json, int runs) {
        SecretRedactor.redactToolOutput(json, MAPPER);
        long best = Long.MAX_VALUE;
        for (int i = 0; i < runs; i++) {
            long t0 = System.nanoTime();
            SecretRedactor.redactToolOutput(json, MAPPER);
            best = Math.min(best, System.nanoTime() - t0);
        }
        return best / 1e6;
    }

    @Test
    void R3_L1_L2_L3_and_A_redact_within_200ms_and_L2_grows_linearly_with_L1() throws Exception {
        Map<String, String> inputs = r2Inputs();
        Map<String, Double> ms = new LinkedHashMap<>();
        String failure = null;
        // A busy machine (other builds running) can inflate one measurement: the minimum of several runs is
        // taken, and the whole set is measured again (up to three times) before a failure is believed.
        for (int attempt = 0; attempt < 3; attempt++) {
            for (Map.Entry<String, String> c : inputs.entrySet()) {
                ms.put(c.getKey(), millis(c.getValue(), attempt == 0 ? 5 : 9));
            }
            failure = null;
            for (Map.Entry<String, Double> e : ms.entrySet()) {
                if (e.getValue() > 200.0) {
                    failure = "R3: " + e.getKey() + " took " + e.getValue() + " ms (bar 200 ms): " + ms;
                }
            }
            if (failure == null && ms.get("L2") > 5.0 * ms.get("L1")) {
                failure = "R3: L2 (" + ms.get("L2") + " ms) must take at most 5 times L1 (" + ms.get("L1") + " ms): " + ms;
            }
            if (failure == null) {
                break;
            }
        }
        assertTrue(failure == null, failure);
    }

    @Test
    void R_adversarial_inputs_with_many_candidates_stay_fast() {
        // Many "://" and "eyJ" candidates inside long runs: the scanners must examine each candidate once.
        String manySchemes = ("https://" + "x".repeat(4000)).repeat(10);
        String manyJwt = "eyJ".repeat(12000);
        String[] inputs = {manySchemes, manyJwt, "https://" + "x".repeat(50000), "eyJ" + "x".repeat(50000)};
        for (String input : inputs) {
            SecretRedactor.redactString(input); // warm
            long t0 = System.nanoTime();
            SecretRedactor.redactString(input);
            double ms = (System.nanoTime() - t0) / 1e6;
            assertTrue(ms <= 200.0, "R3: adversarial input of " + input.length() + " chars took " + ms + " ms");
        }
    }

    @Test
    void R4_urlUserinfoScannerMatchesTheRegexItReplaced() {
        List<String> samples = List.of(
                "",
                "plain text without a scheme",
                "https://user:pass@host/path?q=1#f",
                "https://host/path",
                "https://user@host/",
                "https://:pass@host/",
                "https://user:@host/",
                "https://user:pa:ss@host/",
                "https://user:pass@",
                "https://user:pass@host?x=y#z",
                "1abc://u:p@h",              // the match starts at the first letter of the run
                "x-+1.2a://u:p@h",
                "a://b://c:d@",              // overlapping candidates: the first "://" has no user:pass@
                "://u:p@h",                  // no scheme
                " mailto://u:p@h",           // leading space is kept
                "see https://u:p@h and http://a:b@c and ftp://x:y@z",
                "https://u:p@h\thttps://q:w@e",
                "https://u\n:p@h",           // whitespace ends the user part
                "https://u:p@h://k:l@m",     // a "://" inside the password part cannot match
                "https://u:p@h",
                "https://u:p@h/",
                "https://user:name@host/path with spaces",
                "HTTPS://U:P@H",
                "git+ssh://git@github.com/org/repo.git",   // user without ":pass" stays
                "https://u:p@h?query=1",
                "https://u:p@h#frag",
                "https://u:p@h://",
                "abc:/",
                "abc://",
                "abc://:",
                "abc://:@",
                "abc://u:@",
                "abc://:p@"
        );
        for (String s : samples) {
            assertEquals(REFERENCE_URL_USERINFO.matcher(s).replaceAll("$1" + SecretRedactor.REDACTED + "@"),
                    redactUrlOnly(s), "url userinfo sample: " + s);
        }
        // Random strings over an adversarial alphabet, plus fragment soup.
        Random random = new Random(20261214L);
        char[] alphabet = "aZ9+.-:/@?# _x\teyJ".toCharArray();
        for (int i = 0; i < 4000; i++) {
            int n = random.nextInt(60);
            StringBuilder sb = new StringBuilder(n);
            for (int j = 0; j < n; j++) {
                sb.append(alphabet[random.nextInt(alphabet.length)]);
            }
            differentialUrl(sb.toString());
        }
        String[] fragments = {"https://", "://", "user", ":", "pass", "@", "host", "/", " ", "?", "#", "a", "1", "+", ".", "-", "x@"};
        for (int i = 0; i < 4000; i++) {
            StringBuilder sb = new StringBuilder();
            int pieces = random.nextInt(8);
            for (int j = 0; j < pieces; j++) {
                sb.append(fragments[random.nextInt(fragments.length)]);
            }
            differentialUrl(sb.toString());
        }
    }

    private static void differentialUrl(String s) {
        String expected = REFERENCE_URL_USERINFO.matcher(s).replaceAll("$1" + SecretRedactor.REDACTED + "@");
        assertEquals(expected, redactUrlOnly(s), "url userinfo random sample: " + s);
    }

    /** The other value patterns do not fire on the samples above, so redactString isolates the scanner. */
    private static String redactUrlOnly(String s) {
        String out = SecretRedactor.redactString(s);
        // Patterns other than URL userinfo that could fire on the sample: none contain their triggers
        // (no "sk-", no "Bearer", no "Password=", no "Authorization:", no JWT, no PEM block).
        return out;
    }

    @Test
    void R4_jwtScannerMatchesTheRegexItReplaced() {
        List<String> samples = List.of(
                "",
                "no token here",
                "eyJabc.def.ghi",            // only 3 characters after eyJ: not a token
                "eyJabcd.defg.hijk",         // a plain token
                "eyJabcd.defg.hij",          // a short later segment is fine (revised rule)
                "xeyJabcd.defg.hijk",        // a letter before blocks it
                "_eyJabcd.defg.hijk",
                "-eyJabcd.defg.hijk",        // a hyphen before is not a neighbour (ruling of 2026-12-14)
                ".eyJabcd.defg.hijk",        // a dot before is fine
                "eyJabcd.defg.hijkx",
                "eyJab-cd.def_g.hij-k",
                "eyJabcd.defg.hijk.eyJwxyz.abcd.efgh",
                "eyJabcd.defg.hijk-",
                "eyJabcd.defg.hijk_",
                "eyJabcd..hijk",             // an empty segment after the first is fine (revised rule)
                "eyJabcd.a.b.c.d.e",         // five segments: all of them belong to the token
                "eyJabcd.hijk...",           // trailing dots: empty segments belong to the token
                "eyJ.abcd.efgh",
                "eyJabcd.defg.",
                l3Value(),
                "eyJ" + "x".repeat(50000),
                "eyJeyJeyJeyJeyJeyJ"
        );
        for (String s : samples) {
            assertEquals(REFERENCE_JWT.matcher(s).replaceAll(SecretRedactor.REDACTED), SecretRedactor.redactString(s),
                    "jwt sample: " + (s.length() > 80 ? s.substring(0, 80) + "..." : s));
        }
        Random random = new Random(20261215L);
        char[] alphabet = "eEyJj.-_aZ90:".toCharArray();
        for (int i = 0; i < 4000; i++) {
            int n = random.nextInt(60);
            StringBuilder sb = new StringBuilder(n);
            for (int j = 0; j < n; j++) {
                sb.append(alphabet[random.nextInt(alphabet.length)]);
            }
            differentialJwt(sb.toString());
        }
        String[] fragments = {"eyJ", "ab", "cd", ".", "-", "_", "x", "eyJab", "eyJabc", "eyJabcd", "efgh", "1"};
        for (int i = 0; i < 4000; i++) {
            StringBuilder sb = new StringBuilder();
            int pieces = random.nextInt(10);
            for (int j = 0; j < pieces; j++) {
                sb.append(fragments[random.nextInt(fragments.length)]);
            }
            differentialJwt(sb.toString());
        }
    }

    private static void differentialJwt(String s) {
        assertEquals(REFERENCE_JWT.matcher(s).replaceAll(SecretRedactor.REDACTED), SecretRedactor.redactString(s),
                "jwt random sample: " + s);
    }

    @Test
    void R4_L3_is_masked_as_before() {
        String redacted = SecretRedactor.redactString(l3Value());
        assertEquals(SecretRedactor.REDACTED, redacted, "the whole JWT-shaped value is one masked token");
    }
}
