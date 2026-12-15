package com.debugagent.inspector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.debugagent.tool.MergedTools;
import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10: get_slow_sql used to answer with a bare list, so an application without Hibernate statistics
 * got {@code []} and nothing said why. The answer is an object now that names the precondition; as a view
 * of get_data_source it says the same.
 */
class SqlInspectorSlowSqlAnswerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void withoutAJpaEntityManagerFactoryTheAnswerSaysWhyTheListIsEmpty() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            SqlInspector inspector = new SqlInspector();
            inspector.setApplicationContext(ctx);
            java.util.Map<String, Object> answer = inspector.getSlowSql(null);
            assertEquals(List.of(), answer.get("slow_queries"));
            assertEquals(null, answer.get("hibernate_statistics_enabled"));
            assertTrue(String.valueOf(answer.get("message")).contains("JPA is not on the classpath"), answer.toString());
            assertEquals(null, answer.get("error"));
            assertEquals(10L, answer.get("min_avg_ms"));

            // as a view of get_data_source, through the executor the model's calls go through
            ToolRegistry registry = new ToolRegistry();
            registry.register(inspector);
            registry.applyMerges(List.of(MergedTools.ALL.stream().filter(g -> g.name().equals("get_data_source")).findFirst().orElseThrow()));
            JsonNode view = JSON.readTree(new ToolExecutor(registry).execute("get_data_source", "{\"view\":\"slow_sql\"}"));
            assertEquals("slow_sql", view.get("view").asText(), view.toString());
            assertTrue(view.get("message").asText().contains("JPA is not on the classpath"), view.toString());
            assertTrue(view.get("slow_queries").isArray() && view.get("slow_queries").isEmpty(), view.toString());
            assertFalse(view.get("view").isNull(), view.toString());
        }
    }
}
