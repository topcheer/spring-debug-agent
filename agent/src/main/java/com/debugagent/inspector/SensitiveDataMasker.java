package com.debugagent.inspector;

import com.debugagent.tool.SecretRedactor;

import java.util.Map;

/**
 * Package-private facade delegating inspector secret masking to {@link SecretRedactor}.
 */
final class SensitiveDataMasker {

    static final String REDACTED = SecretRedactor.REDACTED;

    private SensitiveDataMasker() {}

    static boolean isSensitiveKey(String key) {
        return SecretRedactor.isSensitiveKey(key);
    }

    static String maskValue(String value) {
        return SecretRedactor.REDACTED;
    }

    static String maskObject(Object value) {
        return value == null ? null : SecretRedactor.REDACTED;
    }

    static Map<Object, Object> maskMap(Map<?, ?> map) {
        return SecretRedactor.redactMap(map);
    }

    static String redactString(String value) {
        return SecretRedactor.redactString(value);
    }
}
