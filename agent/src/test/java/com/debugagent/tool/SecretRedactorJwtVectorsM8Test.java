package com.debugagent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * M8 rule (secrets never leave the process), JWT vectors: the shared file
 * {@code docs/design/probes/m8/jwt-vectors.json}, copied byte for byte to
 * {@code agent/src/test/resources/m8/jwt-vectors.json} (rule revised on 2026-12-14: a token starts with
 * {@code eyJ}, goes on with at least 4 base64url characters and is followed by two or more
 * dot-separated segments, every further segment included; a segment after the first may be empty; a
 * letter, digit or underscore next to the token blocks it, a hyphen or dot does not).
 *
 * <p>Per vector: {@code redacted: false} must come back exactly as it went in; {@code redacted: true}
 * must change, and no dot-separated segment of 6 or more characters of any of its {@code tokens} may
 * appear in the output (the whole token is masked, not its first segments).
 */
class SecretRedactorJwtVectorsM8Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int EXPECTED_VECTORS = 17;

    private static JsonNode vectors() throws Exception {
        try (InputStream in = SecretRedactorJwtVectorsM8Test.class.getResourceAsStream("/m8/jwt-vectors.json")) {
            assertNotNull(in, "jwt-vectors.json must be on the test classpath (agent/src/test/resources/m8)");
            return MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /** A list of parts: a string, or {"repeat": [unit, times]}. */
    private static String join(Iterable<JsonNode> parts) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : parts) {
            if (part.isTextual()) {
                sb.append(part.asText());
                continue;
            }
            JsonNode repeat = part.get("repeat");
            String unit = repeat.get(0).asText();
            int times = repeat.get(1).asInt();
            for (int i = 0; i < times; i++) {
                sb.append(unit);
            }
        }
        return sb.toString();
    }

    /** The input is the concatenation of the vector's parts. */
    static String inputOf(JsonNode vector) {
        return join(vector.get("parts"));
    }

    /** An entry of {@code tokens} is a string, or a list of parts to join. */
    static List<String> tokensOf(JsonNode vector) {
        List<String> tokens = new ArrayList<>();
        for (JsonNode entry : vector.get("tokens")) {
            tokens.add(entry.isTextual() ? entry.asText() : join(entry));
        }
        return tokens;
    }

    /** Every dot-separated segment of {@code token} that is 6 or more characters long. */
    private static List<String> longSegments(String token) {
        List<String> segments = new ArrayList<>();
        for (String segment : token.split("\\.", -1)) {
            if (segment.length() >= 6) {
                segments.add(segment);
            }
        }
        return segments;
    }

    private static void assertWholeTokenMasked(String name, String output, List<String> tokens) {
        for (String token : tokens) {
            for (String segment : longSegments(token)) {
                assertFalse(output.contains(segment),
                        name + ": a segment of the token survived in the output: " + segment + " | output: " + output);
            }
        }
    }

    @TestFactory
    List<DynamicTest> everyVectorFollowsTheSharedRule() throws Exception {
        JsonNode all = vectors();
        assertEquals(EXPECTED_VECTORS, all.get("vectors").size(), "the shared file has 17 vectors");
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode vector : all.get("vectors")) {
            String name = vector.get("name").asText();
            boolean redacted = vector.get("redacted").asBoolean();
            String input = inputOf(vector);
            for (String entry : new String[]{"redactString", "redactToolOutput"}) {
                tests.add(DynamicTest.dynamicTest(name + " (" + entry + ")", () -> {
                    String output = "redactString".equals(entry)
                            ? SecretRedactor.redactString(input)
                            : SecretRedactor.redactToolOutput(input);
                    if (!redacted) {
                        assertEquals(input, output, name + ": must come back exactly as it went in");
                        return;
                    }
                    assertNotEquals(input, output, name + ": must be changed");
                    assertWholeTokenMasked(name, output, tokensOf(vector));
                }));
            }
        }
        return tests;
    }

    @Test
    void theSharedFileIsTheLeaderCopy() throws Exception {
        JsonNode all = vectors();
        assertEquals(EXPECTED_VECTORS, all.get("vectors").size());
        assertEquals("standard_jwt", all.get("vectors").get(0).get("name").asText());
        assertEquals("first_segment_too_short", all.get("vectors").get(EXPECTED_VECTORS - 1).get("name").asText());
        assertEquals("(?<![A-Za-z0-9_])eyJ[A-Za-z0-9_-]{4,}(?:\\.[A-Za-z0-9_-]*){2,}(?![A-Za-z0-9_])",
                all.get("pattern_python").asText(), "the reference pattern of the shared file");
    }
}
