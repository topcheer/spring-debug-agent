package com.debugagent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified secret redaction (M3 contract).
 *
 * <p>Always active with no disable switch or environment variable. Applied both at
 * egress (every tool result and tool error text before entering LLM history) and at
 * source inside inspectors that read configuration, sessions, requests, or directories.
 *
 * <p>All redacted values use the uniform placeholder {@link #REDACTED} so neither
 * character prefixes/suffixes nor original lengths are exposed. Raw session IDs are
 * replaced with {@code sha256:<first 8 hex chars>}.
 */
public final class SecretRedactor {

    /** Uniform redaction placeholder shared across all six debug-agent ports. */
    public static final String REDACTED = "[REDACTED]";

    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();

    private static final Set<String> METADATA_WORDS = Set.of(
            "count", "size", "length", "enabled", "present", "type", "name",
            "ttl", "expiry", "max", "min", "limit", "timeout", "age", "status",
            "policy", "algorithm", "configured", "required", "rotation"
    );

    /** Single-token sensitive roots (matched as exact token or simple plural). */
    private static final Set<String> SENSITIVE_SINGLE_TOKENS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "credential",
            "authorization", "cookie", "jwt", "bearer", "dsn"
    );

    /**
     * Normalized (lowercase, separators removed) sensitive roots and compounds from the M3 contract.
     */
    private static final List<String> SENSITIVE_COMPACT_ROOTS = List.of(
            "password", "passwd", "secret", "credential", "authorization", "cookie",
            "apikey", "accesskey", "privatekey", "signingkey", "encryptionkey",
            "setcookie", "sessionid", "connectionstring", "clientsecret",
            "accountkey", "sharedaccesskey"
    );

    private static final Pattern SESSION_FINGERPRINT_PATTERN = Pattern.compile("^sha256:[0-9a-f]{8}$");

    // ---- Value-based secret patterns (applied to every string regardless of key name) ----

    private static final Pattern PEM_PRIVATE_KEY_BLOCK = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");

    private static final Pattern PEM_PRIVATE_KEY_TRUNCATED = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*");

    private static final Pattern JWT_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}(?![A-Za-z0-9_-])");

    private static final Pattern SECRET_PREFIX_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_])(?:"
                    + "github_pat_[A-Za-z0-9_]{8,}"
                    + "|ghp_[A-Za-z0-9_]{8,}"
                    + "|sk-[A-Za-z0-9_-]{8,}"
                    + "|AKIA[0-9A-Z]{16}"
                    + "|AIza[0-9A-Za-z_-]{16,}"
                    + "|xox[a-zA-Z]-[A-Za-z0-9-]{8,}"
                    + "|glpat-[A-Za-z0-9_-]{8,}"
                    + "|hvs\\.[A-Za-z0-9_-]{8,}"
                    + ")");

    private static final Pattern URL_USERINFO_PATTERN = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\\s:@?#]+):([^/\\s@?#]+)@");

    private static final Pattern CONN_STRING_SECRET_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(Password|Pwd|AccountKey|SharedAccessKey)\\s*=\\s*"
                    + "(?:\\[REDACTED\\]|\"[^\"]*\"|'[^']*'|[^;\\s&'\",})\\]]+)");

    private static final Pattern QUERY_PARAM_SECRET_PATTERN = Pattern.compile(
            "(?i)((?:^|[?&])(?:"
                    + "password|passwd|pwd|secret|client_?secret|token|access_?token|refresh_?token|id_?token"
                    + "|api[_-]?key|access[_-]?key|private[_-]?key|signing[_-]?key|encryption[_-]?key"
                    + "|account[_-]?key|shared[_-]?access[_-]?key|credential|authorization|cookie"
                    + "|session[_-]?id|jsessionid|jwt|bearer|dsn"
                    + ")=)(?:\\[REDACTED\\]|[^&#\\s\"'<>]+)");

    private static final Pattern SENSITIVE_HEADER_PATTERN = Pattern.compile(
            "(?im)(?<![A-Za-z0-9_-])(Authorization|Set-Cookie|Cookie|X-API-Key)\\s*:\\s*(?:\\[REDACTED\\]|[^\\r\\n]+)");

    private static final Pattern BEARER_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(Bearer)\\s+(?:\\[REDACTED\\]|[^\\s\"'`,;{}()\\[\\]]+)");

    // Matches HTTP Basic base64 credentials without false-matching English prose like "Basic authentication".
    private static final Pattern BASIC_AUTH_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_])(Basic)\\s+(?:\\[REDACTED\\]"
                    + "|(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)"
                    + "|(?=[A-Za-z0-9+/=]{8,}(?![A-Za-z0-9+/=]))(?=[A-Za-z0-9+/=]*[0-9A-Z+/=])[A-Za-z0-9+/]{8,}={0,2})");

    private static final Pattern CONFIG_LINE_PATTERN = Pattern.compile(
            "^(\\s*)([A-Za-z0-9_.\\-/ ]+?)(\\s*[:=]\\s*)(.+)$");

    private static final Pattern REDIS_AUTH_PATTERN = Pattern.compile(
            "(?i)^\\s*(AUTH)(\\s+.*)$");

    private static final Pattern REDIS_REQUIREPASS_PATTERN = Pattern.compile(
            "(?i)^\\s*(CONFIG\\s+SET\\s+(?:requirepass|masterauth))(\\s+.*)$");

    private SecretRedactor() {}

    // ==================== Key Classification ====================

    /**
     * Returns {@code true} if {@code key} denotes a secret/credential rather than
     * metadata (counts, policies, flags, names, timeouts, etc.).
     */
    public static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        List<String> tokens = tokenizeKey(key);
        if (tokens.isEmpty()) {
            return false;
        }
        if (isMetadataKey(tokens)) {
            return false;
        }
        for (String token : tokens) {
            if (SENSITIVE_SINGLE_TOKENS.contains(token)) {
                return true;
            }
            if (token.endsWith("s") && token.length() > 3
                    && SENSITIVE_SINGLE_TOKENS.contains(token.substring(0, token.length() - 1))) {
                return true;
            }
        }
        String compact = String.join("", tokens);
        for (String root : SENSITIVE_COMPACT_ROOTS) {
            if (compact.contains(root)) {
                return true;
            }
        }
        return false;
    }

    /** Returns {@code true} when {@code key} represents a session identifier (and not metadata). */
    public static boolean isSessionIdKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        List<String> tokens = tokenizeKey(key);
        if (tokens.isEmpty() || isMetadataKey(tokens)) {
            return false;
        }
        String compact = String.join("", tokens);
        return compact.contains("sessionid");
    }

    private static boolean isMetadataKey(List<String> tokens) {
        String first = tokens.get(0);
        if ("has".equals(first) || "is".equals(first)) {
            return true;
        }
        for (String token : tokens) {
            if (METADATA_WORDS.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Splits a key on separators ({@code -}, {@code _}, spaces, dots, etc.) and camelCase
     * boundaries, returning lowercase alphanumeric tokens.
     */
    static List<String> tokenizeKey(String key) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int len = key.length();
        for (int i = 0; i < len; i++) {
            char c = key.charAt(i);
            if (!Character.isLetterOrDigit(c)) {
                if (cur.length() > 0) {
                    tokens.add(cur.toString().toLowerCase(Locale.ROOT));
                    cur.setLength(0);
                }
                continue;
            }
            if (cur.length() > 0 && Character.isUpperCase(c)) {
                char prev = key.charAt(i - 1);
                boolean prevLowerOrDigit = Character.isLowerCase(prev) || Character.isDigit(prev);
                boolean nextLower = (i + 1 < len) && Character.isLowerCase(key.charAt(i + 1));
                if (prevLowerOrDigit || (Character.isUpperCase(prev) && nextLower)) {
                    tokens.add(cur.toString().toLowerCase(Locale.ROOT));
                    cur.setLength(0);
                }
            }
            cur.append(c);
        }
        if (cur.length() > 0) {
            tokens.add(cur.toString().toLowerCase(Locale.ROOT));
        }
        return tokens;
    }

    // ==================== Session ID Hashing ====================

    /**
     * Replaces a raw session ID with a deterministic 8-hex-char SHA-256 fingerprint
     * ({@code sha256:<8hex>}). Idempotent if already hashed.
     */
    public static String hashSessionId(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            return rawSessionId;
        }
        if (isSessionIdFingerprint(rawSessionId)) {
            return rawSessionId;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(rawSessionId.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("sha256:");
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return REDACTED;
        }
    }

    /** Returns {@code true} if {@code value} is already a {@code sha256:<8hex>} session fingerprint. */
    public static boolean isSessionIdFingerprint(String value) {
        return value != null && SESSION_FINGERPRINT_PATTERN.matcher(value).matches();
    }

    // ==================== Value-Based String Redaction ====================

    /**
     * Scans a string for secret value features (JWT, PEM private keys, known token prefixes,
     * URL userinfo, connection-string passwords/keys, sensitive query params, Bearer/Basic auth,
     * and sensitive HTTP headers) and replaces them with {@link #REDACTED}.
     */
    public static String redactString(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String s = input;
        if (s.contains("PRIVATE KEY-----")) {
            s = PEM_PRIVATE_KEY_BLOCK.matcher(s).replaceAll(REDACTED);
            s = PEM_PRIVATE_KEY_TRUNCATED.matcher(s).replaceAll(REDACTED);
        }
        s = JWT_PATTERN.matcher(s).replaceAll(REDACTED);
        s = SECRET_PREFIX_PATTERN.matcher(s).replaceAll(REDACTED);
        s = URL_USERINFO_PATTERN.matcher(s).replaceAll("$1" + REDACTED + "@");
        s = CONN_STRING_SECRET_PATTERN.matcher(s).replaceAll("$1=" + REDACTED);
        s = QUERY_PARAM_SECRET_PATTERN.matcher(s).replaceAll("$1" + REDACTED);
        s = SENSITIVE_HEADER_PATTERN.matcher(s).replaceAll("$1: " + REDACTED);
        s = BEARER_PATTERN.matcher(s).replaceAll("$1 " + REDACTED);
        s = BASIC_AUTH_PATTERN.matcher(s).replaceAll("$1 " + REDACTED);
        return s;
    }

    /**
     * Redacts raw configuration file content (JSON, YAML, or Java {@code .properties}):
     * parses JSON recursively when valid, otherwise masks sensitive {@code key: value} /
     * {@code key=value} lines and applies value-feature redaction across every line.
     */
    public static String redactConfigText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String trimmed = text.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                JsonNode parsed = SHARED_MAPPER.readTree(text);
                if (parsed != null && (parsed.isObject() || parsed.isArray())) {
                    JsonNode redacted = redactJsonNode(parsed, SHARED_MAPPER);
                    return redacted == parsed ? text : SHARED_MAPPER.writeValueAsString(redacted);
                }
            } catch (Exception ignored) {
                // Not valid JSON - fall through to line-by-line config redaction.
            }
        }
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            String line = lines[i];
            String stripped = line.trim();
            if (stripped.isEmpty() || stripped.startsWith("#") || stripped.startsWith("//")) {
                out.append(redactString(line));
                continue;
            }
            Matcher m = CONFIG_LINE_PATTERN.matcher(line);
            if (m.matches() && isSensitiveKey(m.group(2).trim())) {
                out.append(m.group(1)).append(m.group(2)).append(m.group(3)).append(REDACTED);
            } else {
                out.append(redactString(line));
            }
        }
        return out.toString();
    }

    /** Redacts credentials in a Redis command string (e.g. {@code AUTH}, {@code CONFIG SET requirepass}). */
    public static String redactRedisCommand(String command) {
        if (command == null || command.isEmpty()) {
            return command;
        }
        String s = REDIS_AUTH_PATTERN.matcher(command).replaceFirst("$1 " + REDACTED);
        s = REDIS_REQUIREPASS_PATTERN.matcher(s).replaceFirst("$1 " + REDACTED);
        return redactString(s);
    }

    // ==================== Recursive Tree & Egress Redaction ====================

    /**
     * Redacts an arbitrary tool output string before it enters the LLM conversation.
     * Parses valid JSON objects/arrays recursively (including nested JSON strings),
     * or falls back to {@link #redactString(String)} for plain text.
     */
    public static String redactToolOutput(String raw) {
        return redactToolOutput(raw, SHARED_MAPPER);
    }

    public static String redactToolOutput(String raw, ObjectMapper mapper) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String trimmed = raw.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                JsonNode parsed = mapper.readTree(raw);
                if (parsed != null && (parsed.isObject() || parsed.isArray())) {
                    JsonNode redacted = redactJsonNode(parsed, mapper);
                    return redacted == parsed ? raw : mapper.writeValueAsString(redacted);
                }
            } catch (Exception ignored) {
                // Fall through to plain-string value redaction.
            }
        }
        return redactString(raw);
    }

    /**
     * Recursively redacts a Jackson {@link JsonNode} tree (objects, arrays, and nested
     * JSON or plain strings). Returns the original {@code node} reference unchanged when
     * no value in the subtree required redaction (identity transform).
     */
    public static JsonNode redactJsonNode(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            boolean changed = false;
            List<Map.Entry<String, JsonNode>> updated = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                JsonNode nextValue = value;
                if (value == null || value.isNull()) {
                    nextValue = value;
                } else if (isSensitiveKey(key)) {
                    if (isSessionIdKey(key) && value.isTextual() && isSessionIdFingerprint(value.asText())) {
                        nextValue = value;
                    } else if (value.isTextual() || value.isNumber() || value.isObject() || value.isArray()) {
                        if (!(value.isTextual() && REDACTED.equals(value.asText()))) {
                            nextValue = TextNode.valueOf(REDACTED);
                            changed = true;
                        }
                    }
                } else {
                    nextValue = redactJsonNode(value, mapper);
                    if (nextValue != value) {
                        changed = true;
                    }
                }
                updated.add(Map.entry(key, nextValue));
            }
            if (!changed) {
                return node;
            }
            ObjectNode copy = mapper.createObjectNode();
            for (Map.Entry<String, JsonNode> e : updated) {
                copy.set(e.getKey(), e.getValue());
            }
            return copy;
        }
        if (node.isArray()) {
            boolean changed = false;
            List<JsonNode> items = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                JsonNode nextItem = redactJsonNode(item, mapper);
                if (nextItem != item) {
                    changed = true;
                }
                items.add(nextItem);
            }
            if (!changed) {
                return node;
            }
            ArrayNode copy = mapper.createArrayNode();
            for (JsonNode item : items) {
                copy.add(item);
            }
            return copy;
        }
        if (node.isTextual()) {
            String original = node.asText();
            String redacted = redactTextValue(original, mapper);
            return original.equals(redacted) ? node : TextNode.valueOf(redacted);
        }
        return node;
    }

    private static String redactTextValue(String text, ObjectMapper mapper) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String trimmed = text.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                JsonNode parsed = mapper.readTree(text);
                if (parsed != null && (parsed.isObject() || parsed.isArray())) {
                    JsonNode redacted = redactJsonNode(parsed, mapper);
                    return redacted == parsed ? text : mapper.writeValueAsString(redacted);
                }
            } catch (Exception ignored) {
                // Not valid JSON - apply value-feature redaction below.
            }
        }
        return redactString(text);
    }

    /**
     * Recursively redacts a Java {@link Map} (used for source-level hardening inside inspectors).
     */
    public static Map<Object, Object> redactMap(Map<?, ?> map) {
        Map<Object, Object> safe = new LinkedHashMap<>();
        if (map == null) {
            return safe;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object rawKey = entry.getKey();
            String keyStr = String.valueOf(rawKey);
            Object rawVal = entry.getValue();
            if (rawVal == null) {
                safe.put(rawKey, null);
            } else if (isSensitiveKey(keyStr)) {
                if (isSessionIdKey(keyStr) && rawVal instanceof String s && isSessionIdFingerprint(s)) {
                    safe.put(rawKey, s);
                } else if (rawVal instanceof Boolean) {
                    safe.put(rawKey, rawVal);
                } else {
                    safe.put(rawKey, REDACTED);
                }
            } else if (rawVal instanceof Map<?, ?> nested) {
                safe.put(rawKey, redactMap(nested));
            } else if (rawVal instanceof String s) {
                safe.put(rawKey, redactString(s));
            } else {
                safe.put(rawKey, rawVal);
            }
        }
        return safe;
    }

    /** Builds a safely JSON-escaped, redacted {@code {"error": "..."}} payload. */
    public static String errorJson(String message) {
        String safe = redactString(message != null ? message : "Error executing tool");
        try {
            return SHARED_MAPPER.writeValueAsString(Map.of("error", safe));
        } catch (Exception e) {
            return "{\"error\":\"Error executing tool\"}";
        }
    }
}
