package com.debugagent.tool;

import com.debugagent.llm.model.ToolDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * M10-S2b: the tool definitions sent to the model stay small and to the point.
 *
 * <ul>
 *   <li>Every tool description is at most {@value #MAX_DESCRIPTION_BYTES} bytes (UTF-8), every parameter
 *       description at most {@value #MAX_PARAMETER_DESCRIPTION_BYTES}: one sentence that says what comes
 *       back, no second sentence of boilerplate (limits and preconditions live in parameter descriptions or
 *       in the answer's message).</li>
 *   <li>What is sent per turn with the mutating gate off stays under {@value #MAX_TOTAL_BYTES} bytes, the
 *       M8 budget, measured with the formula of {@code docs/design/probes/m8/check.py} ({@code
 *       definition_bytes}): compact JSON of name, description and parameters.</li>
 * </ul>
 */
class ToolDefinitionSizeTest {

    static final int MAX_DESCRIPTION_BYTES = 160;
    static final int MAX_PARAMETER_DESCRIPTION_BYTES = 80;
    static final int MAX_TOTAL_BYTES = 85_000;

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void descriptionsParameterTextsAndTheTotalStayWithinTheirBudgets() throws Exception {
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
        List<String> violations = new ArrayList<>();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            ToolRegistry registry = new ToolRegistry();
            for (Class<?> inspector : OfferedToolsSmokeTest.inspectorClasses()) {
                registry.register(OfferedToolsSmokeTest.newInspector(inspector, ctx));
            }
            registry.applyMerges(MergedTools.CORE);
            check(registry.getAllToolDefinitions(), violations);
            int offeredBytes = definitionBytes(registry.getAllToolDefinitions());
            int offered = registry.getAllToolDefinitions().size();

            ToolRegistry.setAllowMutatingTools(true);
            check(registry.getAllToolDefinitions(), violations);
            int allBytes = definitionBytes(registry.getAllToolDefinitions());
            int all = registry.getAllToolDefinitions().size();
            System.out.println("EVIDENCE definition bytes: offered " + offered + " tools " + offeredBytes
                    + " bytes; with the mutating gate open " + all + " tools " + allBytes + " bytes");
            assertTrue(offeredBytes <= MAX_TOTAL_BYTES,
                    "the definitions sent per turn are " + offeredBytes + " bytes, budget " + MAX_TOTAL_BYTES);
        } finally {
            ToolRegistry.setAllowMutatingTools(false);
        }
        if (!violations.isEmpty()) {
            fail(String.join("\n", violations));
        }
    }

    private static void check(List<ToolDefinition> definitions, List<String> violations) {
        for (ToolDefinition definition : definitions) {
            ToolDefinition.FunctionDef function = definition.getFunction();
            String name = function.getName();
            int descriptionBytes = utf8(function.getDescription());
            if (descriptionBytes > MAX_DESCRIPTION_BYTES) {
                violations.add(name + ": description " + descriptionBytes + " bytes > " + MAX_DESCRIPTION_BYTES
                        + ": " + function.getDescription());
            }
            if (function.getParameters() instanceof Map<?, ?> parameters
                    && parameters.get("properties") instanceof Map<?, ?> properties) {
                for (Map.Entry<?, ?> entry : properties.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> property && property.get("description") != null) {
                        int bytes = utf8(String.valueOf(property.get("description")));
                        if (bytes > MAX_PARAMETER_DESCRIPTION_BYTES) {
                            violations.add(name + "." + entry.getKey() + ": parameter description " + bytes
                                    + " bytes > " + MAX_PARAMETER_DESCRIPTION_BYTES + ": " + property.get("description"));
                        }
                    }
                }
            }
        }
    }

    /** The formula of {@code docs/design/probes/m8/check.py}: compact JSON of name, description, parameters. */
    static int definitionBytes(List<ToolDefinition> definitions) throws Exception {
        int total = 0;
        for (ToolDefinition definition : definitions) {
            Map<String, Object> object = new LinkedHashMap<>();
            object.put("name", definition.getFunction().getName());
            object.put("description", definition.getFunction().getDescription());
            object.put("parameters", definition.getFunction().getParameters());
            total += utf8(JSON.writeValueAsString(object));
        }
        return total;
    }

    private static int utf8(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
}
