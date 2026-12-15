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

    /** Hibernate 6.x: String[] getQueries() and QueryStatistics getQueryStatistics(String). */
    public static final class SixStatistics {
        public String[] getQueries() { return new String[]{"select o from Order o", "select c from Customer c"}; }
        public SixQuery getQueryStatistics(String query) {
            return "select o from Order o".equals(query) ? new SixQuery(42, 120, 900, 10, 300, 1, 2) : new SixQuery(9, 3, 5, 1, 10, 0, 0);
        }
    }
    public static final class SixQuery {
        final long[] v;
        SixQuery(long... v) { this.v = v; }

        /** A query Hibernate registered but never executed: its minimum is the Long.MAX_VALUE sentinel. */
        static SixQuery neverExecuted() {
            SixQuery q = new SixQuery(0, 0, 0, 0, 0, 0, 0);
            q.v[3] = Long.MAX_VALUE;
            return q;
        }
        public long getExecutionAvgTime() { return v[0]; }
        public long getExecutionCount() { return v[1]; }
        public long getExecutionMaxTime() { return v[2]; }
        public long getExecutionMinTime() { return v[3]; }
        public long getExecutionRowCount() { return v[4]; }
        public long getCacheHitCount() { return v[5]; }
        public long getCacheMissCount() { return v[6]; }
    }
    /** Hibernate 5.x: Map getQueryStatistics() without arguments. */
    public static final class FiveStatistics {
        public java.util.Map<String, SixQuery> getQueryStatistics() {
            return java.util.Map.of("select p from Product p", new SixQuery(55, 7, 80, 20, 40, 0, 0));
        }
    }
    public static final class NoQueryStatistics { }

    @Test
    void hibernate6QueriesComeThroughGetQueriesAndPerQueryStatistics() {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        assertEquals(null, SqlInspector.readQueryStatistics(new SixStatistics(), 10, out));
        assertEquals(1, out.size(), "only the query over the threshold: " + out);
        assertEquals("select o from Order o", out.get(0).get("query"));
        assertEquals(42L, out.get(0).get("avgTimeMs"));
        assertEquals(42L, out.get(0).get("avgTimeMs") instanceof Long ? 42L : 0L);
        assertEquals(120L, out.get(0).get("executionCount"));
    }

    @Test
    void aQueryThatNeverExecutedHasNoMinimumInsteadOfTheSentinel() {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        SqlInspector.addSlowQueryForTest(out, "select n from Never n", SixQuery.neverExecuted(), 0);
        assertEquals(1, out.size(), "threshold 0 lists it: " + out);
        assertEquals(0L, out.get(0).get("executionCount"));
        assertEquals(null, out.get(0).get("minTimeMs"), "the Long.MAX_VALUE sentinel does not leak: " + out);
    }

    @Test
    void hibernate5FallsBackToTheNoArgumentMethodAndAVersionWithoutBothSaysSo() {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        assertEquals(null, SqlInspector.readQueryStatistics(new FiveStatistics(), 10, out));
        assertEquals("select p from Product p", out.get(0).get("query"));
        assertEquals(55L, out.get(0).get("avgTimeMs"));

        java.util.List<java.util.Map<String, Object>> none = new java.util.ArrayList<>();
        String message = SqlInspector.readQueryStatistics(new NoQueryStatistics(), 10, none);
        assertTrue(none.isEmpty() && message != null && message.contains("neither"), message);
    }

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
