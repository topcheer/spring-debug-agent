package com.debugagent.engine;

import com.debugagent.autoconfigure.DebugAgentProperties;
import com.debugagent.llm.OpenAiClient;
import com.debugagent.llm.model.ChatMessage;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Session table cap / TTL / history inheritance. No LLM is ever called: the engine is
 * constructed directly with an unusable endpoint and only its session bookkeeping is used.
 */
class DebugAgentEngineSessionTest {

    private static DebugAgentEngine engine(DebugAgentProperties props) {
        ToolRegistry registry = new ToolRegistry();
        return new DebugAgentEngine(
                new OpenAiClient("http://127.0.0.1:1", "test-key", 1), registry, new ToolExecutor(registry), props);
    }

    private static DebugAgentProperties props() {
        DebugAgentProperties props = new DebugAgentProperties();
        // Keep the env out of the picture: every hardening knob is set explicitly below.
        props.setMaxSessions(0);
        props.setSessionTtlSeconds(0);
        props.setMaxHistoryMessages(100);
        return props;
    }

    @Test
    void sessionCapEvictsLeastRecentlyActive() {
        DebugAgentProperties props = props();
        props.setMaxSessions(2);
        DebugAgentEngine engine = engine(props);

        ChatSession s1 = engine.getOrCreateSession("s1");
        s1.touch(System.currentTimeMillis() - 3_600_000L); // make s1 the oldest
        engine.getOrCreateSession("s2");
        engine.getOrCreateSession("s3");

        assertEquals(2, engine.sessionCount());
        assertFalse(engine.hasSession("s1"), "least-recently-active session s1 was not evicted");
        assertTrue(engine.hasSession("s2"));
        assertTrue(engine.hasSession("s3"));
    }

    @Test
    void sessionCapNeverEvictsTheSessionJustCreated() {
        DebugAgentProperties props = props();
        props.setMaxSessions(3);
        DebugAgentEngine engine = engine(props);
        // Created within the same millisecond: all share a timestamp, the newest must survive.
        engine.getOrCreateSession("a");
        engine.getOrCreateSession("b");
        engine.getOrCreateSession("c");
        ChatSession newest = engine.getOrCreateSession("d");
        assertEquals(3, engine.sessionCount());
        assertSame(newest, engine.getOrCreateSession("d"));
    }

    @Test
    void sessionCapUnlimitedWhenZero() {
        DebugAgentProperties props = props();
        props.setMaxSessions(0);
        DebugAgentEngine engine = engine(props);
        for (int i = 0; i < 5; i++) {
            engine.getOrCreateSession("s" + i);
        }
        assertEquals(5, engine.sessionCount());
    }

    @Test
    void sessionTtlStartsFreshHistory() {
        DebugAgentProperties props = props();
        props.setSessionTtlSeconds(1);
        DebugAgentEngine engine = engine(props);

        ChatSession stale = engine.getOrCreateSession("t");
        stale.addMessage(ChatMessage.user("old"));
        stale.touch(System.currentTimeMillis() - 2_000L);

        ChatSession fresh = engine.getOrCreateSession("t");
        assertNotSame(stale, fresh, "expired session was reused");
        assertTrue(fresh.getMessages().isEmpty());

        // Within the TTL the same session is returned.
        assertSame(fresh, engine.getOrCreateSession("t"));
    }

    @Test
    void sessionTtlDisabledWhenZero() {
        DebugAgentProperties props = props();
        props.setSessionTtlSeconds(0);
        DebugAgentEngine engine = engine(props);
        ChatSession session = engine.getOrCreateSession("t");
        session.touch(System.currentTimeMillis() - 48L * 3_600_000L);
        assertSame(session, engine.getOrCreateSession("t"));
    }

    @Test
    void sessionInheritsMaxHistoryFromConfig() {
        DebugAgentProperties props = props();
        props.setMaxHistoryMessages(7);
        assertEquals(7, engine(props).getOrCreateSession("h").getMaxHistory());
    }

    @Test
    void blankSessionIdFallsBackToDefault() {
        DebugAgentEngine engine = engine(props());
        assertSame(engine.getOrCreateSession(null), engine.getOrCreateSession(""));
        assertEquals(1, engine.sessionCount());
    }
}
