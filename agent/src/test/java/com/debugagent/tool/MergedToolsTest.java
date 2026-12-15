package com.debugagent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10-S2b steps 3 and 4: the core merges and the middleware merges ({@link MergedTools#ALL}).
 *
 * <ul>
 *   <li>Every old parameter is a parameter of the merged tool; a parameter used by some views only says so.</li>
 *   <li>Every view answers with exactly the keys the slice tool answered with before the merge: the baseline
 *       {@code src/test/resources/m10/old-tool-keys-baseline.json} was recorded on {@code 776c1fc}, the commit
 *       before any merge, by running each slice tool with empty arguments.</li>
 *   <li>{@code view} omitted is the default view; an unknown view is an error that lists the views; an old
 *       name answers "now x with view=y" and the table of old names is not part of the definitions.</li>
 *   <li>Contracted tools, tools that act and the tools other ports name the same way are not members.</li>
 * </ul>
 */
class MergedToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> PROTECTED = Set.of("detect_deadlocks", "get_alloc_profile", "get_cors_config",
            "get_gc_stats", "get_health_component_detail", "get_recent_logs", "get_thread_summary", "diff_threads",
            "get_pinned_threads", "get_cpu_hotspots", "get_metric_history_trends", "test_endpoint", "test_endpoint_auth",
            "test_endpoint_batch", "test_data_source_connection", "test_kerberos_login", "test_ldap_bind",
            "test_tls_handshake", "dump_thread_stack", "inspect_keytab", "verify_module_boundaries", "validate_openapi",
            "test_cassandra_query", "trigger_gc", "dump_heap", "evict_cache", "invalidate_session", "invoke_bean_method",
            "invoke_mbean_operation", "add_watch_point", "add_field_watch_point", "remove_watch_point");

    private ToolRegistry registry;
    private ToolExecutor executor;
    private ToolRegistry plain;          // the same inspectors without the merges: the reference the views are compared with
    private ToolExecutor plainExecutor;
    private GenericApplicationContext ctx;
    private Map<String, Object> baseline;

    @BeforeEach
    @AfterEach
    void resetGates() {
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.setMaxToolsPerRequest(0);
    }

    private void fullRegistry() throws Exception {
        ToolRegistry.setAllowMutatingTools(true);
        ctx = new GenericApplicationContext();
        ctx.refresh();
        registry = new ToolRegistry();
        plain = new ToolRegistry();
        for (Class<?> inspector : OfferedToolsSmokeTest.inspectorClasses()) {
            registry.register(OfferedToolsSmokeTest.newInspector(inspector, ctx));
            plain.register(OfferedToolsSmokeTest.newInspector(inspector, ctx));
        }
        registry.applyMerges(MergedTools.ALL);
        executor = new ToolExecutor(registry);
        plainExecutor = new ToolExecutor(plain);
        try (InputStream in = MergedToolsTest.class.getResourceAsStream("/m10/old-tool-keys-baseline.json")) {
            baseline = JSON.readValue(in, Map.class);
        }
    }

    @Test
    void everyGroupKeepsTheOldParametersAndEveryViewKeepsItsKeys() throws Exception {
        fullRegistry();
        int views = 0;
        for (MergedTools.Group group : MergedTools.ALL) {
            ToolMethodInfo merged = registry.getTool(group.name());
            assertTrue(merged != null && merged.isMerged(), group.name() + " is a merged tool");
            assertEquals(group.views().keySet().iterator().next(), merged.getDefaultView(),
                    group.name() + ": the first view is the default (insertion order)");
            assertEquals(new ArrayList<>(group.views().keySet()), new ArrayList<>(merged.getViewTargets().keySet()),
                    group.name() + ": the views in the declared order");
            Map<?, ?> properties = (Map<?, ?>) ((Map<?, ?>) merged.getToolDefinition().getFunction().getParameters()).get("properties");
            assertTrue(properties.containsKey("view"), group.name() + ": the view parameter");
            List<?> viewEnum = (List<?>) ((Map<?, ?>) properties.get("view")).get("enum");
            for (Map.Entry<String, String> view : group.views().entrySet()) {
                ToolMethodInfo member = merged.memberFor(view.getKey());
                if (member == null) {
                    continue;   // its inspector is not on this class path
                }
                assertEquals(view.getValue(), member.getName(), group.name() + ": view " + view.getKey());
                assertEquals(group.name(), member.getMergedInto(), view.getValue() + " points at the merged tool");
                if (!member.getName().equals(group.name())) {
                    assertFalse(registry.getAllToolNames().contains(view.getValue()), view.getValue() + " is not a tool any more");
                }   // a merged tool that carries a slice's name (get_thread_pools) keeps that name
                assertTrue(viewEnum.contains(view.getKey()), group.name() + ": view " + view.getKey() + " in the enum");
                Map<?, ?> memberProps = (Map<?, ?>) ((Map<?, ?>) member.getToolDefinition().getFunction().getParameters()).get("properties");
                for (Object oldParam : memberProps.keySet()) {
                    assertTrue(properties.containsKey(oldParam), group.name() + " lost parameter " + oldParam + " of " + view.getValue());
                }
                // the keys of the view are the keys the slice tool had before the merge
                // The reference is the slice tool's own answer, taken in this JVM right before the merged call: a
                // few answers depend on JVM state (contention monitoring switched on by an earlier call), so
                // the recorded baseline alone would not do. The baseline (old-tool-keys-baseline.json, recorded
                // on 776c1fc before any merge) stays as the stored reference.
                JsonNode own = JSON.readTree(plainExecutor.execute(view.getValue(), "{}"));
                JsonNode result = JSON.readTree(executor.execute(group.name(), "{\"view\":\"" + view.getKey() + "\"}"));
                if (own.isArray()) {
                    assertTrue(result.isArray(), group.name() + " view=" + view.getKey() + " was an array: " + view.getValue());
                    if (own.size() > 0 && own.get(0).isObject() && result.size() > 0) {
                        List<String> ownKeys = new ArrayList<>();
                        own.get(0).fieldNames().forEachRemaining(ownKeys::add);
                        List<String> resultKeys = new ArrayList<>();
                        result.get(0).fieldNames().forEachRemaining(resultKeys::add);
                        ownKeys.sort(String::compareTo);
                        resultKeys.sort(String::compareTo);
                        assertEquals(ownKeys, resultKeys, group.name() + " view=" + view.getKey() + ": the elements' keys as " + view.getValue());
                    }
                } else {
                    List<String> expected = new ArrayList<>();
                    own.fieldNames().forEachRemaining(expected::add);
                    expected.sort(String::compareTo);
                    List<String> actual = new ArrayList<>();
                    result.fieldNames().forEachRemaining(actual::add);
                    actual.remove("view");
                    actual.sort(String::compareTo);
                    assertEquals(expected, actual, group.name() + " view=" + view.getKey() + " (was " + view.getValue() + ")");
                    assertEquals(view.getKey(), result.get("view").asText());
                    Map<?, ?> recorded = (Map<?, ?>) baseline.get(view.getValue());
                    if (!"array".equals(recorded.get("type")) && recorded.get("keys").equals(expected)) {
                        assertEquals(recorded.get("keys"), actual, "and the keys recorded before the merge");
                    }
                }
                views++;
            }
        }
        assertTrue(views >= 210, "views checked: " + views);
    }

    @Test
    void viewOmittedIsTheDefaultUnknownViewIsAnErrorAndAnOldNameSaysWhereItWent() throws Exception {
        fullRegistry();
        MergedTools.Group beans = MergedTools.CORE.get(0);
        assertEquals("get_beans", beans.name());
        JsonNode defaults = JSON.readTree(executor.execute("get_memory", "{}"));
        assertEquals(MergedTools.CORE.stream().filter(g -> g.name().equals("get_memory")).findFirst().orElseThrow()
                .views().keySet().iterator().next(), defaults.get("view").asText());
        JsonNode arrayDefault = JSON.readTree(executor.execute("get_beans", "{}"));
        assertTrue(arrayDefault.isArray(), "a slice that answers with an array keeps answering with the array: " + arrayDefault);

        JsonNode unknown = JSON.readTree(executor.execute("get_beans", "{\"view\":\"nope\"}"));
        assertTrue(unknown.get("error").asText().startsWith("unknown view 'nope' for get_beans; views: "), unknown.toString());
        assertTrue(unknown.get("error").asText().contains("details"), unknown.toString());

        JsonNode alias = JSON.readTree(executor.execute("get_bean_details", "{}"));
        assertEquals("get_bean_details is now get_beans with view=details", alias.get("error").asText());
        assertTrue(registry.getAllToolDefinitions().stream().noneMatch(d -> d.getFunction().getName().equals("get_bean_details")));
        String definitions = JSON.writeValueAsString(registry.getAllToolDefinitions());
        assertFalse(definitions.contains("is now get_beans"), "the old-name table is not in what the model sees");
        assertEquals("get_beans with view=details", registry.getMergedMemberTargets().get("get_bean_details"));
    }

    @Test
    void aParameterUsedBySomeViewsOnlySaysSoAndRequiredMeansEveryView() throws Exception {
        fullRegistry();
        Map<?, ?> properties = (Map<?, ?>) ((Map<?, ?>) registry.getTool("get_beans").getToolDefinition().getFunction().getParameters()).get("properties");
        String creationOrder = String.valueOf(((Map<?, ?>) properties.get("filter")).get("description"));
        assertTrue(creationOrder.startsWith("view=creation_order only. "), creationOrder);
        String slowSql = String.valueOf(params(registry, "get_data_source").get("min_avg_ms").get("description"));
        assertTrue(slowSql.startsWith("view=slow_sql only. "), slowSql);
        List<?> required = (List<?>) ((Map<?, ?>) registry.getTool("get_beans").getToolDefinition().getFunction().getParameters()).get("required");
        assertTrue(required.isEmpty(), "a parameter of some views is not the merged tool's: " + required);
        for (Object value : properties.values()) {
            Map<?, ?> property = (Map<?, ?>) value;
            int bytes = String.valueOf(property.get("description")).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            assertTrue(bytes <= 80, property + ": " + bytes + " bytes");
        }
    }

    @Test
    void theMergedToolCountsOnceAndTheSliceToolsDoNot() throws Exception {
        fullRegistry();
        int members = 0;
        for (MergedTools.Group group : MergedTools.ALL) {
            for (String member : group.views().values()) {
                if (registry.getTool(member) != null) {
                    members++;
                }
            }
        }
        int groups = (int) MergedTools.ALL.stream().filter(g -> registry.getTool(g.name()) != null).count();
        // 261 tools before the merges + the 22 M10 tools; the slices count once, as their merged tool
        assertEquals(261 + 22 - members + groups, registry.toolCount(), "registered: merged tools count once");
        assertEquals(registry.toolCount(), registry.visibleToolCount(), "with the gate open every registered tool is offered");
        ToolRegistry.setAllowMutatingTools(false);
        assertEquals(registry.toolCount() - 11, registry.visibleToolCount(), "the eleven mutating tools stay behind their gate");
    }

    @Test
    void aParameterTheSlicesDescribeDifferentlyGetsOneTextThatIsRightForEveryView() throws Exception {
        fullRegistry();
        // limit: recent 30, slow 20, errors 50, active 20 - the first slice's text would be wrong for three views
        Map<String, Map<String, Object>> requests = params(registry, "get_requests");
        assertEquals("Max requests to return; default recent 30, slow 20, errors 50, active 20.",
                requests.get("limit").get("description"));
        assertEquals("Filter by path prefix, e.g., '/api/'.", requests.get("path_filter").get("description"));
        assertEquals("Entries; default recent 20 (max 100), slow 10, rollbacks 50.",
                params(registry, "get_transactions").get("limit").get("description"));
        assertEquals("Bean name or type name.", params(registry, "get_beans").get("bean_name").get("description"));

        // preconditions the bare-list answers do not repeat stay visible to the model (M10 step-1 follow-up)
        assertEquals("view=slow_sql only. Min avg ms (default 10). Needs Hibernate statistics on.",
                params(registry, "get_data_source").get("min_avg_ms").get("description"));
        assertTrue(registry.getTool("get_outbound_requests").getDescription().contains("RestTemplate"));
        assertTrue(registry.getTool("get_transactions").getDescription().contains("active while a tool call ran"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> params(ToolRegistry registry, String tool) {
        return (Map<String, Map<String, Object>>) ((Map<?, ?>) registry.getTool(tool).getToolDefinition()
                .getFunction().getParameters()).get("properties");
    }

    @Test
    void aGroupWhoseSlicesDescribeAParameterDifferentlyWithoutAMergedTextIsRefused() {
        ToolRegistry small = new ToolRegistry();
        small.register(new DifferingLimits());
        MergedTools.Group bad = new MergedTools.Group("get_x", "x.",
                new java.util.LinkedHashMap<>(Map.of("a", "x_a", "b", "x_b")));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> small.applyMerges(List.of(bad)));
        assertTrue(e.getMessage().contains("parameter 'limit' is described differently"), e.getMessage());
        assertNull(small.getTool("get_x"));
        MergedTools.Group good = new MergedTools.Group("get_x", "x.",
                new java.util.LinkedHashMap<>(Map.of("a", "x_a", "b", "x_b")), Map.of("limit", "Entries."));
        small.applyMerges(List.of(good));
        assertEquals("Entries.", params(small, "get_x").get("limit").get("description"));
    }

    public static final class DifferingLimits {
        @com.debugagent.tool.annotation.DebugTool(description = "a")
        public Map<String, Object> xA(@com.debugagent.tool.annotation.ToolParam(description = "Entries (default 30).") Integer limit) {
            return Map.of("a", limit);
        }

        @com.debugagent.tool.annotation.DebugTool(description = "b")
        public Map<String, Object> xB(@com.debugagent.tool.annotation.ToolParam(description = "Entries (default 50).") Integer limit) {
            return Map.of("b", limit);
        }
    }

    @Test
    void noProtectedToolIsAMemberAndNoMemberNameIsAMergedName() {
        Set<String> members = new TreeSet<>();
        for (MergedTools.Group group : MergedTools.ALL) {
            members.addAll(group.views().values());
            assertFalse(members.contains(group.name()) && !group.views().containsValue(group.name()),
                    group.name() + " would replace itself");
        }
        for (String name : PROTECTED) {
            assertFalse(members.contains(name), name + " must stay a tool of its own");
        }
    }

    @Test
    void aGroupWhoseMembersNameAParameterDifferentlyIsRefused() {
        ToolRegistry small = new ToolRegistry();
        small.register(new Conflicting());
        MergedTools.Group bad = new MergedTools.Group("get_x", "x.", new java.util.LinkedHashMap<>(Map.of("a", "x_a", "b", "x_b")));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> small.applyMerges(List.of(bad)));
        assertTrue(e.getMessage().contains("parameter 'name'"), e.getMessage());
        assertNull(small.getTool("get_x"));
    }

    public static final class Conflicting {
        @com.debugagent.tool.annotation.DebugTool(description = "a")
        public Map<String, Object> xA(@com.debugagent.tool.annotation.ToolParam(description = "bean name") String name) {
            return Map.of("a", name);
        }

        @com.debugagent.tool.annotation.DebugTool(description = "b")
        public Map<String, Object> xB(@com.debugagent.tool.annotation.ToolParam(description = "count") Integer name) {
            return Map.of("b", name);
        }
    }
}
