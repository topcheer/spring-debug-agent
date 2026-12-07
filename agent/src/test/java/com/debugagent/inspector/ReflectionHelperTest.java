package com.debugagent.inspector;

import org.junit.jupiter.api.Test;

import java.net.ConnectException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReflectionHelperTest {

    private static boolean mentionsJavaTaxonomy(String s) {
        return s.contains("Exception") || s.contains("Error");
    }

    @Test
    void messageLessConnectExceptionIsDescribedInPlainWords() {
        // The CI runner's Elasticsearch tools leaked exactly this: a ConnectException whose message is null.
        String described = ReflectionHelper.describe(new ConnectException());
        assertFalse(mentionsJavaTaxonomy(described), described);
        assertTrue(described.toLowerCase().contains("connection"), described);
    }

    @Test
    void causeChainMessageWinsOverTypeFallback() {
        RuntimeException wrapped = new RuntimeException(new IllegalStateException("Elasticsearch client is not configured"));
        String described = ReflectionHelper.describe(wrapped);
        assertTrue(described.contains("Elasticsearch client is not configured"), described);
    }

    @Test
    void unknownTypeNeverExposesExceptionSuffix() {
        class Weird extends RuntimeException {
        }
        String described = ReflectionHelper.describe(new Weird());
        assertFalse(mentionsJavaTaxonomy(described), described);
        assertTrue(described.contains("Weird"), described);
    }

    @Test
    void ownMessageIsReturnedVerbatim() {
        assertTrue(ReflectionHelper.describe(new IllegalStateException("x is required")).contains("x is required"));
    }
}
