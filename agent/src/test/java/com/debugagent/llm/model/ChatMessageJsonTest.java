package com.debugagent.llm.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatMessageJsonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    // The tool round-trip must use the OpenAI wire names. ChatMessage had no
    // @JsonProperty, so the follow-up request carried "toolCalls" / "toolCallId"
    // and OpenAI-compatible providers did not recognise the tool exchange.
    @Test
    void toolRoundTripUsesTheOpenAiWireNames() throws Exception {
        String assistant = mapper.writeValueAsString(
                ChatMessage.assistant(null, List.of(new ToolCall("call_1", "get_build_info", "{}"))));
        String tool = mapper.writeValueAsString(ChatMessage.tool("call_1", "result"));

        assertTrue(assistant.contains("\"tool_calls\":"), assistant);
        assertTrue(assistant.contains("\"id\":\"call_1\""), assistant);
        assertFalse(assistant.contains("toolCalls"), assistant);
        assertTrue(tool.contains("\"tool_call_id\":\"call_1\""), tool);
        assertFalse(tool.contains("toolCallId"), tool);

        // The request model carries the same names in both directions.
        ChatMessage read = mapper.readValue(tool, ChatMessage.class);
        assertEquals("call_1", read.getToolCallId());
        assertEquals("tool", read.getRole());
    }
}
