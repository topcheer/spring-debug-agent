package com.debugagent.inspector;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Shared sensitive-key detection and value masking for diagnostic inspectors.
 * Ensures configuration properties, environment properties, and bean fields
 * never send secrets in plain text to the LLM.
 */
final class SensitiveDataMasker {

    private SensitiveDataMasker() {}

    static boolean isSensitiveKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("password")
                || lower.contains("secret")
                || lower.contains("credential")
                || lower.contains("token")
                || (lower.contains("key") && !lower.contains("keyword"));
    }

    static String maskValue(String value) {
        if (value == null || value.length() <= 4) {
            return "****";
        }
        return value.substring(0, 2) + "****"
                + value.substring(value.length() - 2);
    }

    static String maskObject(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof char[] chars) {
            return maskValue(new String(chars));
        }
        return maskValue(String.valueOf(value));
    }

    static Map<Object, Object> maskMap(Map<?, ?> map) {
        Map<Object, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object rawKey = entry.getKey();
            Object rawVal = entry.getValue();
            if (isSensitiveKey(String.valueOf(rawKey)) && rawVal != null) {
                safe.put(rawKey, maskObject(rawVal));
            } else {
                safe.put(rawKey, rawVal);
            }
        }
        return safe;
    }
}
