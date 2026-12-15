package com.debugagent.inspector;

import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M10-S2b: get_runtime_info says how many tools are registered, offered and not offered, and the limit. */
class JvmInspectorRuntimeInfoM10Test {

    @Test
    void runtimeInfoReportsTheToolCounts() {
        ToolRegistry.setMaxToolsPerRequest(0);
        try {
            ToolRegistry registry = new ToolRegistry();
            registry.register(new JvmInspector());
            registry.getAllToolDefinitions();   // the counts are those of the last definitions built
            Map<?, ?> result = new JvmInspector().getRuntimeInfo();
            Map<?, ?> tools = (Map<?, ?>) result.get("tools");
            assertEquals(registry.toolCount(), tools.get("registered"));
            assertEquals(registry.visibleToolCount(), tools.get("offered"));
            assertEquals(0, tools.get("notOffered"));
            assertEquals(0, tools.get("maxToolsPerRequest"));
            assertTrue(((Number) result.get("uptimeMs")).longValue() >= 0);
        } finally {
            ToolRegistry.setMaxToolsPerRequest(0);
        }
    }
}
