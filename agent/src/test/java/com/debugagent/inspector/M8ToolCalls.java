package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/** Calls one inspector's tool through the path the engine uses (registry -> ToolExecutor, M5/M3/M6 included). */
final class M8ToolCalls {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private M8ToolCalls() {
    }

    static JsonNode call(Object inspector, String tool, String arguments) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(inspector);
        ToolExecutor executor = new ToolExecutor(registry, 30, 12000);
        return MAPPER.readTree(executor.execute(tool, arguments));
    }

    static JsonNode call(Object inspector, String tool) throws Exception {
        return call(inspector, tool, "{}");
    }

    /** The parameter names the tool's schema offers the model (snake_case), in definition order. */
    static List<String> parameterNames(Object inspector, String tool) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(inspector);
        for (com.debugagent.llm.model.ToolDefinition definition : registry.getAllToolDefinitions()) {
            if (tool.equals(definition.getFunction().getName())) {
                JsonNode parameters = MAPPER.valueToTree(definition.getFunction().getParameters());
                JsonNode properties = parameters == null ? null : parameters.get("properties");
                List<String> names = new ArrayList<>();
                if (properties != null) {
                    properties.fieldNames().forEachRemaining(names::add);
                }
                return names;
            }
        }
        throw new IllegalStateException(tool + " is not registered");
    }

    /** The JSON text of the tool's definition, the bytes of which the model pays for every turn. */
    static String definitionJson(Object inspector, String tool) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(inspector);
        for (com.debugagent.llm.model.ToolDefinition definition : registry.getAllToolDefinitions()) {
            if (tool.equals(definition.getFunction().getName())) {
                try {
                    return MAPPER.writeValueAsString(definition);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        throw new IllegalStateException(tool + " is not registered");
    }
}
