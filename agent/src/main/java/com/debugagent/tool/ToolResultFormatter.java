package com.debugagent.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Budgeted, shape-aware formatting of tool results (milestone M6).
 *
 * <p>A serialized result that fits the budget is returned exactly as it was produced. One that does
 * not fit is trimmed by shape, in rounds that each start from the original result: arrays with more
 * than {@value #ARRAY_LIMIT} items keep the first K items (K = 20, then 10, 5, 2) and the object
 * holding the array gets a sibling {@code <field>_truncated} count; string values longer than
 * {@value #STRING_LIMIT} characters keep their first 2000 characters plus a suffix; containers at
 * depth 7 or deeper become {@code [object, depth limit]}. The first round that fits wins. If even
 * K = 2 does not fit, a small fallback object is returned. The output is always valid JSON, never
 * a half-cut document, and never splits a surrogate pair.
 *
 * <p>The budget is measured on the final string the engine writes into the tool message, i.e. after
 * secret redaction, using {@link String#length()} (UTF-16 units). Numbers are never converted:
 * trimming works on the serialized tree, so every number keeps the digits it was serialized with.
 *
 * <p>Shared rules: {@code docs/design/m6-rules.md} and the M6 section of
 * {@code docs/design/optimization-plan.md}. The budget setting is
 * {@code debug-agent.tool-result-max-chars} / {@code DEBUG_AGENT_TOOL_RESULT_MAX_CHARS}.
 */
public final class ToolResultFormatter {

    /** Default budget in characters when the setting is unset, empty or not an integer. */
    public static final int DEFAULT_MAX_CHARS = 12000;
    /** Lower clamp for the budget. */
    public static final int MIN_MAX_CHARS = 1000;
    /** Upper clamp for the budget. */
    public static final int MAX_MAX_CHARS = 100000;

    /** Arrays with more items than this are trimmed in a round; smaller arrays are left alone. */
    static final int ARRAY_LIMIT = 50;
    /** String values longer than this are trimmed in a round. */
    static final int STRING_LIMIT = 2000;
    /** The top-level container is level 1; containers deeper than this many levels are replaced. */
    static final int DEPTH_LIMIT = 6;
    /** Items kept per round; each round starts from the original result. */
    static final int[] KEEPS = {20, 10, 5, 2};

    static final String DEPTH_MARK = "[object, depth limit]";
    static final String TRUNCATED_KEY = "truncated";
    static final String TRUNCATED_SUFFIX = "_truncated";
    /** U+2026 HORIZONTAL ELLIPSIS, written as an escape so the source stays plain ASCII. */
    static final String ELLIPSIS = "\u2026";

    /** Below this budget the fallback preview uses (budget - 400) characters instead of 2000. */
    private static final int FALLBACK_FULL_PREVIEW_MIN_BUDGET = 2400;
    private static final int FALLBACK_PREVIEW_CHARS = 2000;
    private static final int FALLBACK_PREVIEW_RESERVE = 400;

    /** The only text that counts as an integer for the budget: optional sign, ASCII digits, nothing else. */
    private static final java.util.regex.Pattern INTEGER_PATTERN = java.util.regex.Pattern.compile("[+-]?[0-9]+");

    private ToolResultFormatter() {}

    /** Clamps an integer budget into {@value #MIN_MAX_CHARS}..{@value #MAX_MAX_CHARS}. */
    public static int clampBudget(int value) {
        return Math.min(Math.max(value, MIN_MAX_CHARS), MAX_MAX_CHARS);
    }

    /**
     * Parses the raw text of a budget setting (property, agent arg or environment variable):
     * unset, empty or not an integer gives {@value #DEFAULT_MAX_CHARS}; an integer is clamped into
     * {@value #MIN_MAX_CHARS}..{@value #MAX_MAX_CHARS}.
     *
     * <p>An integer is exactly an optional {@code +} or {@code -} followed by ASCII digits, taken as
     * written: the text is not trimmed, and {@code " 500 "}, {@code "1_000"}, {@code "1.0"},
     * {@code "1e3"} and non-ASCII digits are not integers (leader's ruling, 2026-12-13).
     */
    public static int parseBudget(String raw) {
        if (raw == null || !INTEGER_PATTERN.matcher(raw).matches()) {
            return DEFAULT_MAX_CHARS;
        }
        final java.math.BigInteger value = new java.math.BigInteger(raw);
        if (value.compareTo(java.math.BigInteger.valueOf(MIN_MAX_CHARS)) < 0) {
            return MIN_MAX_CHARS;
        }
        if (value.compareTo(java.math.BigInteger.valueOf(MAX_MAX_CHARS)) > 0) {
            return MAX_MAX_CHARS;
        }
        return value.intValue();
    }

    /**
     * Formats one tool result.
     *
     * @param serialized the result after redaction, serialized; this is the string the budget is
     *                   measured against and the string returned untouched when it fits
     * @param tree       the tree {@code serialized} was written from (the redacted result)
     * @param maxChars   the configured budget; clamped here as well
     * @param mapper     the mapper that produced {@code serialized}
     * @return the string the engine writes into the tool message
     */
    public static String format(String serialized, JsonNode tree, int maxChars, ObjectMapper mapper) {
        return format(serialized, tree, maxChars, mapper, null);
    }

    /**
     * The same, with a note to carry into the fallback when the result itself is not an object (an array
     * cannot carry a key): the executor's "not offered to the model ..." note for a tool outside the limit.
     */
    public static String format(String serialized, JsonNode tree, int maxChars, ObjectMapper mapper, String note) {
        int budget = clampBudget(maxChars);
        if (serialized.length() <= budget) {
            return serialized;
        }
        if (note != null && tree != null && tree.isArray()) {
            // the array becomes an object that can carry the note; the rounds then trim that object
            ObjectNode wrapper = mapper.createObjectNode();
            wrapper.put("note", note);
            wrapper.set("items", tree);
            tree = wrapper;
        }
        try {
            for (int keep : KEEPS) {
                Round round = new Round(mapper);
                JsonNode trimmed = trimTopLevel(tree, keep, round);
                if (!round.changed) {
                    break; // nothing in this result can be trimmed; later rounds would be identical
                }
                String text = mapper.writeValueAsString(trimmed);
                if (text.length() <= budget) {
                    return text;
                }
            }
        } catch (JsonProcessingException | RuntimeException e) {
            // fall through to the fallback: a result must never come back as half a document
        }
        return fallback(serialized, budget, mapper, tree, note);
    }

    /** Keys of the top level that the fallback keeps: they explain the result and must not be trimmed away. */
    static final String[] CARRIED_KEYS = {"note", "message"};

    /** One trimming round from the top level. */
    private static JsonNode trimTopLevel(JsonNode tree, int keep, Round round) {
        if (tree.isObject()) {
            JsonNode out = trimValue(tree, 1, keep, round);
            if (round.changed) {
                ((ObjectNode) out).put(TRUNCATED_KEY, true);
            }
            return out;
        }
        if (tree.isArray()) {
            if (tree.size() > ARRAY_LIMIT) {
                round.changed = true;
                ObjectNode wrapper = round.mapper.createObjectNode();
                ArrayNode items = wrapper.putArray("items");
                for (int i = 0; i < keep; i++) {
                    items.add(trimValue(tree.get(i), 2, keep, round));
                }
                wrapper.put("items" + TRUNCATED_SUFFIX, tree.size() - keep);
                wrapper.put(TRUNCATED_KEY, true);
                return wrapper;
            }
            ArrayNode items = round.mapper.createArrayNode();
            for (JsonNode item : tree) {
                items.add(trimValue(item, 2, keep, round));
            }
            if (round.changed) {
                ObjectNode wrapper = round.mapper.createObjectNode();
                wrapper.set("items", items);
                wrapper.put(TRUNCATED_KEY, true);
                return wrapper;
            }
            return tree;
        }
        if (tree.isTextual() && tree.textValue().length() > STRING_LIMIT) {
            round.changed = true;
            ObjectNode wrapper = round.mapper.createObjectNode();
            wrapper.set("result", TextNode.valueOf(trimmedString(tree.textValue())));
            wrapper.put(TRUNCATED_KEY, true);
            return wrapper;
        }
        return tree;
    }

    /**
     * Trims one value sitting at the given level (the top-level container is level 1). Builds new
     * containers; the tool's own result object is never modified. Scalar nodes are returned as the
     * same node, so numbers keep their exact digits.
     */
    private static JsonNode trimValue(JsonNode value, int level, int keep, Round round) {
        if (value.isObject()) {
            if (level > DEPTH_LIMIT) {
                round.changed = true;
                return TextNode.valueOf(DEPTH_MARK);
            }
            ObjectNode out = round.mapper.createObjectNode();
            Set<String> formatterKeys = new HashSet<>();
            Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String name = field.getKey();
                JsonNode child = field.getValue();
                if (formatterKeys.contains(name)) {
                    continue; // the formatter already wrote this key; its value wins (rule 13)
                }
                if (child.isArray()) {
                    int childLevel = level + 1;
                    if (childLevel > DEPTH_LIMIT) {
                        out.put(name, DEPTH_MARK);
                        round.changed = true;
                    } else if (child.size() > ARRAY_LIMIT) {
                        ArrayNode kept = out.putArray(name);
                        for (int i = 0; i < keep; i++) {
                            kept.add(trimValue(child.get(i), childLevel + 1, keep, round));
                        }
                        out.put(name + TRUNCATED_SUFFIX, child.size() - keep);
                        formatterKeys.add(name + TRUNCATED_SUFFIX);
                        round.changed = true;
                    } else {
                        ArrayNode kept = out.putArray(name);
                        for (JsonNode item : child) {
                            kept.add(trimValue(item, childLevel + 1, keep, round));
                        }
                    }
                } else {
                    out.set(name, trimValue(child, level + 1, keep, round));
                }
            }
            return out;
        }
        if (value.isArray()) {
            // An array nested directly inside an array has no field name for a sibling count.
            if (level > DEPTH_LIMIT) {
                round.changed = true;
                return TextNode.valueOf(DEPTH_MARK);
            }
            if (value.size() > ARRAY_LIMIT) {
                round.changed = true;
                ObjectNode wrapper = round.mapper.createObjectNode();
                ArrayNode items = wrapper.putArray("items");
                for (int i = 0; i < keep; i++) {
                    items.add(trimValue(value.get(i), level + 1, keep, round));
                }
                wrapper.put("items" + TRUNCATED_SUFFIX, value.size() - keep);
                return wrapper;
            }
            ArrayNode out = round.mapper.createArrayNode();
            for (JsonNode item : value) {
                out.add(trimValue(item, level + 1, keep, round));
            }
            return out;
        }
        if (value.isTextual() && value.textValue().length() > STRING_LIMIT) {
            round.changed = true;
            return TextNode.valueOf(trimmedString(value.textValue()));
        }
        return value;
    }

    /** The first 2000 characters of a long string plus the exact suffix; never splits a pair. */
    private static String trimmedString(String text) {
        return cutAtCharacter(text, STRING_LIMIT) + ELLIPSIS + " " + "[truncated, total " + text.length() + " chars]";
    }

    /**
     * The fallback for results that still do not fit after the K = 2 round: never a half document,
     * and sized so that the fallback object itself fits the budget.
     */
    private static String fallback(String serialized, int budget, ObjectMapper mapper, JsonNode tree, String note) {
        int previewChars = budget >= FALLBACK_FULL_PREVIEW_MIN_BUDGET
                ? FALLBACK_PREVIEW_CHARS
                : budget - FALLBACK_PREVIEW_RESERVE;
        // A top-level note or message explains the result (M10: "not offered to the model ...", the
        // window tools' own-cost notes): the fallback object carries it, so the preview gives it room.
        if (tree != null && tree.isObject()) {
            for (String key : CARRIED_KEYS) {
                JsonNode value = tree.get(key);
                if (value != null && value.isTextual()) {
                    previewChars -= key.length() + value.textValue().length() + 8;
                }
            }
        }
        boolean ownNote = tree != null && tree.isObject() && tree.has("note");
        if (note != null && !ownNote) {
            previewChars -= "note".length() + note.length() + 8;
        }
        while (true) {
            ObjectNode fallback = mapper.createObjectNode();
            fallback.put("error", "result too large");
            fallback.put("chars", serialized.length());
            String preview = previewChars > 0 ? cutAtCharacter(serialized, previewChars) : "";
            fallback.put("preview", preview + ELLIPSIS);
            if (tree != null && tree.isObject()) {
                for (String key : CARRIED_KEYS) {
                    JsonNode value = tree.get(key);
                    if (value != null && value.isTextual()) {
                        fallback.put(key, value.textValue());
                    }
                }
            }
            if (note != null && !ownNote) {
                fallback.put("note", note);
            }
            String text;
            try {
                text = mapper.writeValueAsString(fallback);
            } catch (JsonProcessingException e) {
                return handWrittenFallback(serialized.length(), preview + ELLIPSIS);
            }
            if (text.length() <= budget || previewChars <= 0) {
                return text;
            }
            // Escaped characters in the preview made it longer than its character count: halve the
            // preview and rebuild, repeating until the fallback object fits (the same loop in every port).
            previewChars /= 2;
        }
    }

    /** Last resort if the mapper cannot even write the three-field fallback object. */
    private static String handWrittenFallback(int chars, String preview) {
        StringBuilder sb = new StringBuilder(preview.length() + 64);
        sb.append("{\"error\":\"result too large\",\"chars\":").append(chars).append(",\"preview\":\"");
        for (int i = 0; i < preview.length(); i++) {
            char c = preview.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c < 0x20) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append("\"}").toString();
    }

    /** The first {@code end} characters, moved one unit earlier if that would split a surrogate pair. */
    static String cutAtCharacter(String text, int end) {
        if (end >= text.length()) {
            return text;
        }
        if (end > 0 && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        return text.substring(0, end);
    }

    /** Per-round working state. */
    private static final class Round {
        final ObjectMapper mapper;
        boolean changed;

        Round(ObjectMapper mapper) {
            this.mapper = mapper;
        }
    }
}
