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

    private static final String PEM_BEGIN = "-----BEGIN ";
    private static final String PEM_END = "-----END ";
    private static final String PEM_KEY_SUFFIX = "PRIVATE KEY-----";

    // ---- Value-based secret patterns (applied to every string regardless of key name) ----

    // URL userinfo and JWT values are matched by the linear scanners redactUrlUserInfo and redactJwtTokens
    // below (M8 rule R): their regex forms backtracked quadratically on long strings (about 7 s for
    // 50,000 characters). The regexes they are equivalent to (JWT boundaries per the ruling of
    // 2026-12-14: a letter, digit or underscore next to the token blocks it, a hyphen or dot does not):
    //   URL userinfo: ([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\s:@?#]+):([^/\s@?#]+)@  ->  "$1" + REDACTED + "@"
    //   JWT (revised 2026-12-14, same as jwt-vectors.json):
    //                (?<![A-Za-z0-9_])eyJ[A-Za-z0-9_-]{4,}(?:\.[A-Za-z0-9_-]*){2,}(?![A-Za-z0-9_])
    // The PEM block regex became redactPemBlocks (M8, pem_flood): its lazy [\s\S]*? scanned to the end
    // of the text from every BEGIN header that has no END, which is quadratic on a flood of headers.
    //   block:     -----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----
    //   truncated: -----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*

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
            s = redactPemBlocks(s);
        }
        if (s.contains("eyJ")) {
            s = redactJwtTokens(s);
        }
        s = SECRET_PREFIX_PATTERN.matcher(s).replaceAll(REDACTED);
        if (s.contains("://")) {
            s = redactUrlUserInfo(s);
        }
        s = CONN_STRING_SECRET_PATTERN.matcher(s).replaceAll("$1=" + REDACTED);
        s = QUERY_PARAM_SECRET_PATTERN.matcher(s).replaceAll("$1" + REDACTED);
        s = SENSITIVE_HEADER_PATTERN.matcher(s).replaceAll("$1: " + REDACTED);
        s = BEARER_PATTERN.matcher(s).replaceAll("$1 " + REDACTED);
        s = BASIC_AUTH_PATTERN.matcher(s).replaceAll("$1 " + REDACTED);
        return s;
    }

    // ==================== Linear value scanners (M8 rule R) ====================

    /**
     * Linear-time equivalent of the two PEM replacements redactString used before M8, in that order:
     * the block regex (a BEGIN header, anything, the nearest END header) and the truncated-block
     * regex (a BEGIN header to the end of the text), each replaced by {@link #REDACTED}.
     *
     * <p>A header is {@code -----BEGIN } or {@code -----END }, a run of upper-case letters, digits and
     * spaces, then {@code PRIVATE KEY-----}. The block regex's lazy {@code [\s\S]*?} expanded from
     * every BEGIN header to the end of the text when no END followed, which is quadratic on a text
     * made of BEGIN headers (422 ms for 50,000 characters). A match always contains exactly one BEGIN
     * header, so each BEGIN is examined once: it takes the first valid END header after it; when none
     * follows, no later BEGIN has one either and the truncated form covers from this BEGIN to the end.
     */
    static String redactPemBlocks(String s) {
        int len = s.length();
        int from = 0;
        int copied = 0;
        StringBuilder out = null;
        while (true) {
            int begin = s.indexOf(PEM_BEGIN, from);
            if (begin < 0) {
                break;
            }
            int headerEnd = pemHeaderEnd(s, begin, PEM_BEGIN);
            if (headerEnd < 0) {
                from = begin + 1;
                continue;
            }
            int end = headerEnd;
            int blockEnd = -1;
            while (true) {
                int candidate = s.indexOf(PEM_END, end);
                if (candidate < 0) {
                    break;
                }
                int candidateEnd = pemHeaderEnd(s, candidate, PEM_END);
                if (candidateEnd >= 0) {
                    blockEnd = candidateEnd;
                    break;
                }
                end = candidate + 1;
            }
            if (out == null) {
                out = new StringBuilder(len + 32);
            }
            out.append(s, copied, begin).append(REDACTED);
            if (blockEnd < 0) {
                copied = len;
                break;
            }
            copied = blockEnd;
            from = blockEnd;
        }
        if (out == null) {
            return s;
        }
        out.append(s, copied, len);
        return out.toString();
    }

    /**
     * End (exclusive) of the marker header that starts with {@code prefix} at {@code start}, or -1
     * when the run between the prefix and the first {@code PRIVATE KEY-----} holds any other character.
     */
    private static int pemHeaderEnd(String s, int start, String prefix) {
        int body = start + prefix.length();
        int suffix = s.indexOf(PEM_KEY_SUFFIX, body);
        if (suffix < 0) {
            return -1;
        }
        for (int i = body; i < suffix; i++) {
            char c = s.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == ' ')) {
                return -1;
            }
        }
        return suffix + PEM_KEY_SUFFIX.length();
    }

    private static boolean isUrlSchemeChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '+' || c == '.' || c == '-';
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /** Exactly the characters Java's regex {@code \\s} matches (no UNICODE_CHARACTER_CLASS). */
    private static boolean isRegexSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
    }

    /** Stop set of the regex class {@code [^/\\s:@?#]} (user part). */
    private static boolean isUrlUserStop(char c) {
        return c == '/' || c == ':' || c == '@' || c == '?' || c == '#' || isRegexSpace(c);
    }

    /** Stop set of the regex class {@code [^/\\s@?#]} (password part: a colon is allowed inside). */
    private static boolean isUrlPasswordStop(char c) {
        return c == '/' || c == '@' || c == '?' || c == '#' || isRegexSpace(c);
    }

    /**
     * Linear-time equivalent of
     * {@code ([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\\s:@?#]+):([^/\\s@?#]+)@} replaced by {@code $1[REDACTED]@}.
     *
     * <p>The regex engine tried every start position and scanned the run of scheme characters to its
     * end each time, which is quadratic on a long string of letters. A match always contains exactly
     * one {@code ://}, so every {@code ://} occurrence is examined once: the scheme is the run of scheme
     * characters ending right before it (starting at the run's first letter), the user part is the
     * run up to the first {@code /, whitespace, :, @, ?} or {@code #} and must be followed by a colon,
     * and the password part is the run up to the first {@code /, whitespace, @, ?} or {@code #} and
     * must be followed by an at sign. Backtracking cannot produce any other match because every
     * character given back belongs to the class that was just consumed.
     */
    private static String redactUrlUserInfo(String s) {
        int len = s.length();
        int from = 0;
        int copied = 0;
        StringBuilder out = null;
        while (true) {
            int k = s.indexOf("://", from);
            if (k < 0) {
                break;
            }
            int runStart = k;
            while (runStart > 0 && isUrlSchemeChar(s.charAt(runStart - 1))) {
                runStart--;
            }
            int start = -1;
            for (int i = runStart; i < k; i++) {
                if (isAsciiLetter(s.charAt(i))) {
                    start = i;
                    break;
                }
            }
            if (start >= 0) {
                int userEnd = k + 3;
                while (userEnd < len && !isUrlUserStop(s.charAt(userEnd))) {
                    userEnd++;
                }
                if (userEnd > k + 3 && userEnd < len && s.charAt(userEnd) == ':') {
                    int passEnd = userEnd + 1;
                    while (passEnd < len && !isUrlPasswordStop(s.charAt(passEnd))) {
                        passEnd++;
                    }
                    if (passEnd > userEnd + 1 && passEnd < len && s.charAt(passEnd) == '@') {
                        if (out == null) {
                            out = new StringBuilder(len + 32);
                        }
                        out.append(s, copied, start).append(s, start, k + 3).append(REDACTED).append('@');
                        copied = passEnd + 1;
                        from = passEnd + 1;
                        continue;
                    }
                }
            }
            from = k + 1;
        }
        if (out == null) {
            return s;
        }
        out.append(s, copied, len);
        return out.toString();
    }

    private static boolean isJwtChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
    }

    /** A letter, digit or underscore right before a candidate blocks it; a hyphen or dot does not (ruling of 2026-12-14). */
    private static boolean isJwtNeighbourChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
    }

    /** End (exclusive) of the run of JWT characters starting at {@code from}. */
    private static int jwtRunEnd(String s, int from) {
        int len = s.length();
        int end = from;
        while (end < len && isJwtChar(s.charAt(end))) {
            end++;
        }
        return end;
    }

    /**
     * Linear-time equivalent of the shared reference pattern
     * {@code (?<![A-Za-z0-9_])eyJ[A-Za-z0-9_-]{4,}(?:\.[A-Za-z0-9_-]*){2,}(?![A-Za-z0-9_])}
     * (rule revised on 2026-12-14) replaced by {@link #REDACTED}: a token starts with {@code eyJ},
     * goes on with at least 4 base64url characters and is followed by two or more dot-separated
     * segments, every further segment included (a five-segment JWE is masked whole); a segment after
     * the first may be empty (an encrypted token whose key is not in the token) or short; a letter,
     * digit or underscore right before or after the token blocks it, a hyphen or dot does not.
     *
     * <p>Every {@code eyJ} occurrence is one candidate. The first segment is the run of JWT
     * characters that follows, and the dot groups are consumed while a dot keeps following, so the
     * greedy quantifiers never need to backtrack: the lookahead is implied because a letter, digit or
     * underscore is a JWT character and can never sit right after a consumed run. After a failed
     * candidate the scan skips to the end of its first segment: every later {@code eyJ} inside that
     * run would see the same, already failed, first segment and the same dot groups.
     */
    private static String redactJwtTokens(String s) {
        int len = s.length();
        int from = 0;
        int copied = 0;
        StringBuilder out = null;
        while (true) {
            int p = s.indexOf("eyJ", from);
            if (p < 0) {
                break;
            }
            if (p > 0 && isJwtNeighbourChar(s.charAt(p - 1))) {
                from = p + 1;
                continue;
            }
            int seg1 = p + 3;
            int end1 = jwtRunEnd(s, seg1);
            boolean matched = false;
            if (end1 - seg1 >= 4) {
                int end = end1;
                int groups = 0;
                while (end < len && s.charAt(end) == '.') {
                    end = jwtRunEnd(s, end + 1);
                    groups++;
                }
                if (groups >= 2) {
                    if (out == null) {
                        out = new StringBuilder(len);
                    }
                    out.append(s, copied, p).append(REDACTED);
                    copied = end;
                    from = end;
                    matched = true;
                }
            }
            if (!matched) {
                from = Math.max(p + 1, end1 - 2);
            }
        }
        if (out == null) {
            return s;
        }
        out.append(s, copied, len);
        return out.toString();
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
