package com.debugagent.autoconfigure;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the transport-neutral parts of the guard (limiter window, body bound, query parsing). */
class AgentRequestGuardTest {

    @Test
    void rateLimitWindowIsFixedToOneMinute() {
        AtomicLong now = new AtomicLong(1_000_000L);
        AgentRequestGuard guard = new AgentRequestGuard("", "*", 64, 2, now::get);

        assertTrue(guard.tryAcquire("ip"));
        assertTrue(guard.tryAcquire("ip"));
        assertFalse(guard.tryAcquire("ip"));

        // Still the same window: still limited.
        now.addAndGet(59_999L);
        assertFalse(guard.tryAcquire("ip"));

        // New window: fresh budget.
        now.addAndGet(1L);
        assertTrue(guard.tryAcquire("ip"));
        assertTrue(guard.tryAcquire("ip"));
        assertFalse(guard.tryAcquire("ip"));
    }

    @Test
    void rateLimitTableResetsWhenTooManyIpsTracked() {
        AtomicLong now = new AtomicLong(1_000_000L);
        AgentRequestGuard guard = new AgentRequestGuard("", "*", 64, 60, now::get);
        for (int i = 0; i <= AgentRequestGuard.MAX_TRACKED_IPS; i++) {
            assertTrue(guard.tryAcquire("10." + (i >> 8) + "." + (i & 0xff) + ".1"));
        }
        assertEquals(AgentRequestGuard.MAX_TRACKED_IPS + 1, guard.trackedIpCount());

        // One more distinct address: the table is reset to bound memory.
        assertTrue(guard.tryAcquire("203.0.113.9"));
        assertEquals(1, guard.trackedIpCount());
    }

    @Test
    void bodyLimitChecksContentLengthAndBoundsTheRead() throws IOException {
        AgentRequestGuard guard = new AgentRequestGuard("", "*", 8, 0);
        assertEquals("12345678", guard.readBody(new ByteArrayInputStream("12345678".getBytes(StandardCharsets.UTF_8)), 8));
        assertThrows(AgentRequestGuard.BodyTooLargeException.class,
                () -> guard.readBody(new ByteArrayInputStream(new byte[0]), 9));
        // Unknown length (-1) with an oversized stream is still caught by the bounded read.
        assertThrows(AgentRequestGuard.BodyTooLargeException.class,
                () -> guard.readBody(new ByteArrayInputStream("123456789".getBytes(StandardCharsets.UTF_8)), -1));
        // A lying Content-Length cannot shrink an oversized stream either.
        assertThrows(AgentRequestGuard.BodyTooLargeException.class,
                () -> guard.readBody(new ByteArrayInputStream("123456789".getBytes(StandardCharsets.UTF_8)), 3));

        AgentRequestGuard unlimited = new AgentRequestGuard("", "*", 0, 0);
        String big = "x".repeat(100_000);
        assertEquals(big, unlimited.readBody(new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8)), -1));
    }

    @Test
    void readBodyPropagatesStreamFailures() {
        AgentRequestGuard guard = new AgentRequestGuard("", "*", 8, 0);
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("client went away");
            }
        };
        assertThrows(IOException.class, () -> guard.readBody(broken, -1));
    }

    @Test
    void jsonValidityCheck() {
        assertTrue(AgentRequestGuard.isValidJson("{\"a\":1}"));
        assertTrue(AgentRequestGuard.isValidJson("[1,2]"));
        assertTrue(AgentRequestGuard.isValidJson("null"));
        assertFalse(AgentRequestGuard.isValidJson("{not json"));
        assertFalse(AgentRequestGuard.isValidJson(""));
        assertFalse(AgentRequestGuard.isValidJson(null));
    }

    @Test
    void queryParameterDecoding() {
        assertEquals("a b", AgentRequestGuard.queryParameter("api_key=a+b&x=1", "api_key"));
        assertEquals("s%20k", AgentRequestGuard.queryParameter("api_key=s%2520k", "api_key"));
        assertEquals("", AgentRequestGuard.queryParameter("api_key&x=1", "api_key"));
        assertEquals("zzz", AgentRequestGuard.queryParameter("x=1&api_key=zzz", "api_key"));
        assertEquals("1", AgentRequestGuard.queryParameter("x=1&api_key=zzz", "x"));
        assertNull(AgentRequestGuard.queryParameter("x=1", "api_key"));
        assertNull(AgentRequestGuard.queryParameter(null, "api_key"));
        assertNull(AgentRequestGuard.queryParameter("", "api_key"));
    }

    @Test
    void errorJsonEscapesQuotesAndNewlines() {
        assertEquals("{\"error\":\"a\\\"b\\nc\"}", AgentRequestGuard.errorJson("a\"b\nc"));
    }

    @Test
    void blankCorsOriginNormalisesToWildcard() {
        AgentRequestGuard anonymous = new AgentRequestGuard("", "", 64, 0);
        assertEquals("*", anonymous.corsHeaders().get("Access-Control-Allow-Origin"));
        AgentRequestGuard authenticated = new AgentRequestGuard("k", null, 64, 0);
        assertTrue(authenticated.corsHeaders().isEmpty());
    }
}
