package com.debugagent.tool;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10-S2b: the README's tool tables name exactly the registered tools, no more and no fewer. Only the names
 * are compared (the rows' wording is checked by {@link ToolDefinitionSizeTest} through the registry): the
 * tables with the header {@code | Tool | Description | Details |} are the tool tables; other tables (metrics,
 * properties) are not.
 */
class ReadmeToolTableTest {

    private static final Pattern ROW = Pattern.compile("^\\| `([a-z0-9_]+)` \\| (.*) \\|$");
    private static final Pattern TOOL_HEADER = Pattern.compile("^\\| Tool \\| Description \\| Details \\|$");

    @Test
    void theReadmeToolTablesNameExactlyTheRegisteredTools() throws Exception {
        Set<String> registered = registeredToolNames();
        Set<String> inReadme = readmeToolNames(Paths.get("..", "README.md"));
        Set<String> missing = new TreeSet<>(registered);
        missing.removeAll(inReadme);
        Set<String> unknown = new TreeSet<>(inReadme);
        unknown.removeAll(registered);
        assertTrue(missing.isEmpty(), "registered tools without a README row: " + missing);
        assertTrue(unknown.isEmpty(), "README rows that are not registered tools: " + unknown);
        assertEquals(registered.size(), inReadme.size(), "every tool has exactly one row");
    }

    private static Set<String> registeredToolNames() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);
        ToolRegistry.resetEndpointAllowedHosts();
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            ToolRegistry registry = new ToolRegistry();
            for (Class<?> inspector : OfferedToolsSmokeTest.inspectorClasses()) {
                registry.register(OfferedToolsSmokeTest.newInspector(inspector, ctx));
            }
            registry.applyMerges(MergedTools.CORE);
            Set<String> names = new TreeSet<>();
            registry.getAllToolDefinitions().forEach(d -> names.add(d.getFunction().getName()));
            return names;
        } finally {
            ToolRegistry.setAllowMutatingTools(false);
        }
    }

    /** The names in the rows of every table whose header is the tool-table header. */
    static Set<String> readmeToolNames(Path readme) throws IOException {
        List<String> lines = Files.readAllLines(readme, StandardCharsets.UTF_8);
        Set<String> names = new TreeSet<>();
        List<String> duplicates = new ArrayList<>();
        boolean inToolTable = false;
        for (String line : lines) {
            if (TOOL_HEADER.matcher(line).matches()) {
                inToolTable = true;
                continue;
            }
            if (!line.startsWith("|")) {
                inToolTable = false;
                continue;
            }
            Matcher row = ROW.matcher(line);
            if (inToolTable && row.matches() && !line.startsWith("|---")) {
                if (!names.add(row.group(1))) {
                    duplicates.add(row.group(1));
                }
            }
        }
        assertTrue(duplicates.isEmpty(), "tools with more than one README row: " + duplicates);
        return names;
    }
}
