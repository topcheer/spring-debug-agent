package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** M8 step 2: {@code get_process_info} reports the host name (the leader's ruling on the narrower equivalents). */
class ProcessInfoHostnameM8Test {

    @Test
    void theAnswerCarriesTheHostName() throws Exception {
        Map<String, Object> direct = new JvmInspector().getProcessInfo();
        assertTrue(direct.containsKey("hostname"), "hostname missing: " + direct);

        JsonNode r = M8ToolCalls.call(new JvmInspector(), "get_process_info");
        assertTrue(r.has("hostname"), r.toString());
        assertTrue(r.has("pid") && r.has("availableProcessors"), "the existing keys stay: " + r);
    }
}
