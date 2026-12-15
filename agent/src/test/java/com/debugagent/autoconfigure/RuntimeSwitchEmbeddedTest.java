package com.debugagent.autoconfigure;

import com.debugagent.RuntimeSwitch;
import com.debugagent.metrics.MetricRecorder;
import com.debugagent.metrics.MetricSample;
import com.debugagent.tool.ToolRegistry;
import com.debugagent.web.AgentController;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runtime switch in the embedded mode: the filter hands a switched-off agent's request to the
 * host (its own 404), the controller mappings decline, the flight recorder pauses, and the
 * auto-configuration loads when {@code enabled} is true <em>or</em> {@code runtime-toggle} is on.
 */
class RuntimeSwitchEmbeddedTest {

    /** The health body starts with these two keys (M10 adds the tool counts after them). */
    private static final String HEALTH_BODY = "{\"status\":\"ok\",\"agent\":\"spring-debug-agent\",";

    private Function<String, String> savedEnv;

    @BeforeEach
    void isolate() {
        savedEnv = DebugAgentProperties.envReader;
        DebugAgentProperties.envReader = key -> null;
        RuntimeSwitch.resetForTest();
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    @AfterEach
    void restore() {
        DebugAgentProperties.envReader = savedEnv;
        RuntimeSwitch.resetForTest();
        ToolRegistry.setAllowMutatingTools(false);
        ToolRegistry.resetEndpointAllowedHosts();
    }

    // ==================== Properties ====================

    private static DebugAgentProperties bind(Map<String, String> properties) {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("test", new HashMap<String, Object>(properties)));
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind("debug-agent", DebugAgentProperties.class)
                .get();
    }

    @Test
    void toggleAndFileResolvePropertyThenEnvironmentThenDefault() {
        assertFalse(new DebugAgentProperties().isRuntimeToggle(), "the switch must be inert by default");
        assertEquals("", new DebugAgentProperties().getEnabledFile());

        DebugAgentProperties.envReader = key -> switch (key) {
            case "DEBUG_AGENT_RUNTIME_TOGGLE" -> "true";
            case "DEBUG_AGENT_ENABLED_FILE" -> "/etc/myapp/debug-agent.enabled";
            default -> null;
        };
        DebugAgentProperties fromEnv = new DebugAgentProperties();
        assertTrue(fromEnv.isRuntimeToggle());
        assertEquals("/etc/myapp/debug-agent.enabled", fromEnv.getEnabledFile());

        DebugAgentProperties fromProperty = bind(Map.of(
                "debug-agent.runtime-toggle", "false",
                "debug-agent.enabled-file", "/from/property"));
        assertFalse(fromProperty.isRuntimeToggle(), "the property must beat the env var");
        assertEquals("/from/property", fromProperty.getEnabledFile());

        DebugAgentProperties.envReader = key -> "DEBUG_AGENT_RUNTIME_TOGGLE".equals(key) ? "maybe" : null;
        assertFalse(new DebugAgentProperties().isRuntimeToggle(), "an unparsable env value keeps the safe default");
    }

    @Test
    void springBindsTheDashedAndTheCamelCaseForm() {
        DebugAgentProperties dashed = bind(Map.of(
                "debug-agent.runtime-toggle", "true",
                "debug-agent.enabled-file", "/tmp/dashed"));
        assertTrue(dashed.isRuntimeToggle());
        assertEquals("/tmp/dashed", dashed.getEnabledFile());

        DebugAgentProperties camel = bind(Map.of(
                "debug-agent.runtimeToggle", "true",
                "debug-agent.enabledFile", "/tmp/camel"));
        assertTrue(camel.isRuntimeToggle());
        assertEquals("/tmp/camel", camel.getEnabledFile());
    }

    // ==================== Auto-configuration condition ====================

    private static ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner()
                .withPropertyValues(properties)
                .withUserConfiguration(DebugAgentAutoConfiguration.class);
    }

    private static ApplicationContextRunner withEnvironmentVariables(Map<String, String> variables) {
        return new ApplicationContextRunner().withInitializer(context -> {
            SystemEnvironmentPropertySource source = new SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new HashMap<String, Object>(variables));
            context.getEnvironment().getPropertySources().addLast(source);
        }).withUserConfiguration(DebugAgentAutoConfiguration.class);
    }

    private static void assertLoaded(AssertableApplicationContext context) {
        assertNull(context.getStartupFailure());
        assertTrue(context.containsBean("agentController"), "the auto-configuration did not load");
        assertTrue(context.containsBean("agentRequestFilter"), "the request filter did not load");
    }

    private static void assertNotLoaded(AssertableApplicationContext context) {
        assertNull(context.getStartupFailure());
        assertFalse(context.containsBean("agentController"), "the auto-configuration loaded although it must not");
        assertFalse(context.containsBean("runtimeSwitch"), "a hard-off agent creates nothing, not even the switch");
    }

    @Test
    void loadsByDefaultWithAnInertSwitchAndExposesTheBean() {
        runner().run(context -> {
            assertLoaded(context);
            RuntimeSwitch bean = context.getBean(RuntimeSwitch.class);
            assertNotNull(bean, "RuntimeSwitch is exposed as a bean for injection");
            assertTrue(RuntimeSwitch.isEnabled());
            assertFalse(RuntimeSwitch.isToggleable(), "no opt-in in the properties: the switch is inert");
        });
    }

    @Test
    void enabledFalseAloneStaysHardOffAndLoadsNothing() {
        runner("debug-agent.enabled=false").run(RuntimeSwitchEmbeddedTest::assertNotLoaded);
        withEnvironmentVariables(Map.of("DEBUG_AGENT_ENABLED", "false")).run(RuntimeSwitchEmbeddedTest::assertNotLoaded);
    }

    @Test
    void enabledFalseWithTheToggleLoadsBehindAClosedGateThatNothingCanOpen() {
        runner("debug-agent.enabled=false", "debug-agent.runtime-toggle=true").run(context -> {
            assertLoaded(context);
            assertNotNull(context.getBean(RuntimeSwitch.class));
            assertFalse(RuntimeSwitch.isEnabled(), "the agent must start switched off");
            assertFalse(RuntimeSwitch.isToggleable());
            assertFalse(RuntimeSwitch.setEnabled(true), "a hard-off agent could be switched on from inside the process");
            assertFalse(RuntimeSwitch.isEnabled());
        });
    }

    @Test
    void toggleBindsFromTheEnvironmentVariablesToo() {
        withEnvironmentVariables(Map.of(
                "DEBUG_AGENT_ENABLED", "false",
                "DEBUG_AGENT_RUNTIME_TOGGLE", "true",
                "DEBUG_AGENT_ENABLED_FILE", "/etc/myapp/debug-agent.enabled")).run(context -> {
            assertLoaded(context);
            assertTrue(context.getBean(DebugAgentProperties.class).isRuntimeToggle());
            assertFalse(RuntimeSwitch.isEnabled(), "enabled=false wins over the toggle: closed");
        });

        // The property beats the env var, like every hardening property.
        withEnvironmentVariables(Map.of("DEBUG_AGENT_ENABLED", "false", "DEBUG_AGENT_RUNTIME_TOGGLE", "true"))
                .withPropertyValues("debug-agent.runtime-toggle=false")
                .run(RuntimeSwitchEmbeddedTest::assertNotLoaded);
    }

    @Test
    void aSetPropertyKeepsTheFormerRuleOnlyTrueIsOn() {
        runner("debug-agent.enabled=false", "debug-agent.runtime-toggle=maybe").run(RuntimeSwitchEmbeddedTest::assertNotLoaded);
        runner("debug-agent.enabled=maybe").run(RuntimeSwitchEmbeddedTest::assertNotLoaded);
        runner("debug-agent.enabled=TRUE").run(RuntimeSwitchEmbeddedTest::assertLoaded);
        runner("debug-agent.enabled=false", "debug-agent.runtime-toggle=True").run(RuntimeSwitchEmbeddedTest::assertLoaded);
    }

    @Test
    void optInThroughThePropertiesMakesTheContextSwitchable() {
        runner("debug-agent.runtime-toggle=true").run(context -> {
            assertLoaded(context);
            assertTrue(RuntimeSwitch.isToggleable());
            assertTrue(RuntimeSwitch.isEnabled());
            assertTrue(RuntimeSwitch.setEnabled(false));
            assertFalse(RuntimeSwitch.isEnabled());
            assertTrue(RuntimeSwitch.setEnabled(true));
        });
    }

    @Test
    void aHardOffContextNeverAnswersEvenWhenAnEarlierContextLeftTheGateOpen() {
        // Another context in the same JVM configured the process-wide gate first (first wins).
        RuntimeSwitch.configure(true, false, "");
        assertTrue(RuntimeSwitch.isEnabled());

        runner("debug-agent.enabled=false", "debug-agent.runtime-toggle=true").run(context -> {
            assertLoaded(context);
            FilterRegistrationBean<?> registration = context.getBean("agentRequestFilter", FilterRegistrationBean.class);
            MockFilterChain chain = passThrough((AgentRequestFilter) registration.getFilter(), "GET", "/agent/api/health", null);
            assertNotNull(chain.getRequest(), "a hard-off context let the agent answer");
            assertTrue(RuntimeSwitch.isEnabled(), "the first configuration wins; the filter decides on its own");
        });
    }

    // ==================== Request filter ====================

    private static AgentRequestFilter filter(String apiKey) {
        return new AgentRequestFilter(new AgentRequestGuard(apiKey, "*", 1 << 20, 60), "/agent");
    }

    private static MockHttpServletRequest request(String method, String pathWithQuery, String body) {
        int questionMark = pathWithQuery.indexOf('?');
        String path = questionMark >= 0 ? pathWithQuery.substring(0, questionMark) : pathWithQuery;
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        if (questionMark >= 0) {
            request.setQueryString(pathWithQuery.substring(questionMark + 1));
        }
        request.setServletPath(path);
        if (body != null) {
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
        }
        return request;
    }

    /** The host's view: a chain with nothing of the agent behind it. */
    private static MockFilterChain passThrough(AgentRequestFilter filter, String method, String path, String body) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request(method, path, body), new MockHttpServletResponse(), chain);
        return chain;
    }

    /** Stands in for whatever sits behind the filter (the agent's controller or the host's own 404 handling). */
    private static final HttpServlet ECHO = new HttpServlet() {
        @Override
        protected void service(HttpServletRequest req, jakarta.servlet.http.HttpServletResponse res) throws IOException {
            res.setStatus(200);
            res.getWriter().write("handled");
        }
    };

    /** Drives the filter against the echo servlet so the open state has real statuses. */
    private static MockHttpServletResponse answer(AgentRequestFilter filter, String method, String path, String body) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(method, path, body), response, new MockFilterChain(ECHO));
        return response;
    }

    /** Endpoints that must all disappear when the gate closes, with what each answers while open. */
    private static final String[][] OPEN_200 = {
            {"GET", "/agent", null},
            {"GET", "/agent/", null},
            {"GET", "/agent/api/health", null},
            {"POST", "/agent/api/chat", "{\"message\":\"hi\"}"},
            {"POST", "/agent/api/clear", "{\"sessionId\":\"x\"}"},
    };

    @Test
    void withoutTheOptInNothingChanges() throws Exception {
        RuntimeSwitch.configure(true, false, "");
        assertFalse(RuntimeSwitch.setEnabled(false));
        for (String[] c : OPEN_200) {
            assertEquals(200, answer(filter(""), c[0], c[1], c[2]).getStatus(), c[0] + " " + c[1]);
        }
        assertEquals(204, answer(filter(""), "OPTIONS", "/agent/api/chat", null).getStatus());
    }

    @Test
    void closedGateHandsEveryAgentRequestToTheHostUntouched() throws Exception {
        RuntimeSwitch.configure(true, true, "");
        assertTrue(RuntimeSwitch.setEnabled(false));

        for (String[] c : OPEN_200) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter("").doFilter(request(c[0], c[1], c[2]), response, chain);
            assertNotNull(chain.getRequest(), c[0] + " " + c[1] + " was not handed to the host");
            assertEquals(200, response.getStatus(), "the filter wrote a status: " + c[1]);
            assertEquals("", response.getContentAsString(), "the filter wrote a body: " + c[1]);
            assertTrue(response.getHeaderNames().isEmpty(), "the filter wrote headers: " + response.getHeaderNames());
        }
        // OPTIONS is the one exception to the pass-through: the host's not-found handling answers it directly.
        MockHttpServletResponse preflight = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter("").doFilter(request("OPTIONS", "/agent/api/chat", null), preflight, chain);
        assertNull(chain.getRequest(), "a preflight reached the host's resource handler (which answers 200)");
        assertEquals(404, preflight.getStatus());
        assertEquals("", preflight.getContentAsString(), "a CORS policy leaked while closed");
        assertTrue(preflight.getHeaderNames().isEmpty(), "the filter wrote headers: " + preflight.getHeaderNames());

        assertTrue(RuntimeSwitch.setEnabled(true));
        for (String[] c : OPEN_200) {
            assertEquals(200, answer(filter(""), c[0], c[1], c[2]).getStatus(), c[0] + " " + c[1]);
        }
        assertEquals(204, answer(filter(""), "OPTIONS", "/agent/api/chat", null).getStatus());
    }

    @Test
    void closedGatePrecedesAuthAndCors() throws Exception {
        AgentRequestFilter guarded = new AgentRequestFilter(new AgentRequestGuard("secret", "https://ops.example.com", 1 << 20, 60), "/agent");
        RuntimeSwitch.configure(true, true, "");

        MockHttpServletResponse open = answer(guarded, "GET", "/agent/api/health", null);
        assertEquals(401, open.getStatus());
        assertEquals("https://ops.example.com", open.getHeader("Access-Control-Allow-Origin"));

        RuntimeSwitch.setEnabled(false);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        guarded.doFilter(request("GET", "/agent/api/health", null), response, chain);
        assertNotNull(chain.getRequest(), "a closed agent must not answer, not even with 401");
        assertEquals("", response.getContentAsString(), "an auth challenge leaked: " + response.getContentAsString());
        assertNull(response.getHeader("Access-Control-Allow-Origin"), "a CORS header leaked while closed");
        MockHttpServletResponse preflight = new MockHttpServletResponse();
        guarded.doFilter(request("OPTIONS", "/agent/api/chat", null), preflight, new MockFilterChain());
        assertEquals(404, preflight.getStatus(), "an open agent answers preflights with 204, a closed one must not");
        assertNull(preflight.getHeader("Access-Control-Allow-Origin"), "the explicit CORS origin leaked");

        RuntimeSwitch.setEnabled(true);
        assertEquals(401, answer(guarded, "GET", "/agent/api/health", null).getStatus());
    }

    @Test
    void requestsOutsideTheBasePathAreNeverTouched() throws Exception {
        RuntimeSwitch.configure(true, true, "");
        RuntimeSwitch.setEnabled(false);
        assertNotNull(passThrough(filter(""), "GET", "/orders/42", null).getRequest());
        assertNotNull(passThrough(filter(""), "GET", "/agents", null).getRequest(), "/agents is not beneath /agent");
    }

    // ==================== Controller mappings ====================

    @Test
    void controllerMappingsDeclineWith404WhileClosed() throws Exception {
        RuntimeSwitch.configure(true, true, "");
        AgentController controller = new AgentController();

        MockHttpServletResponse open = new MockHttpServletResponse();
        assertTrue(controller.health(open).startsWith(HEALTH_BODY), controller.health(open));
        assertTrue(controller.chatPage(request("GET", "/agent", null), new MockHttpServletResponse()).contains("<!DOCTYPE html>"));

        assertTrue(RuntimeSwitch.setEnabled(false));
        MockHttpServletResponse health = new MockHttpServletResponse();
        assertNull(controller.health(health), "health answered while the agent is switched off");
        assertEquals(404, health.getStatus());
        assertEquals("", health.getContentAsString(), "the agent wrote a 404 body of its own");

        MockHttpServletResponse page = new MockHttpServletResponse();
        assertNull(controller.chatPage(request("GET", "/agent", null), page));
        assertEquals(404, page.getStatus());
        // The POST endpoints take the raw body and look at it only after the gate.
        MockHttpServletResponse chat = new MockHttpServletResponse();
        assertNull(controller.chat("{\"message\":", chat), "chat answered while the agent is switched off");
        assertEquals(404, chat.getStatus());
        MockHttpServletResponse clear = new MockHttpServletResponse();
        assertNull(controller.clear("{\"sessionId\":\"default\"}", clear));
        assertEquals(404, clear.getStatus());

        assertTrue(RuntimeSwitch.setEnabled(true));
        String healthBody = controller.health(new MockHttpServletResponse());
        assertTrue(healthBody.startsWith(HEALTH_BODY), healthBody);
        assertTrue(healthBody.contains("\"offeredToolCount\""), healthBody);
    }

    // ==================== Flight recorder ====================

    @Test
    void recorderTakesNoSampleWhileClosedAndResumesWhenOpen() {
        MetricRecorder recorder = MetricRecorder.getInstance();
        recorder.stop();
        recorder.clear();
        AtomicInteger calls = new AtomicInteger();
        recorder.setCollector(() -> {
            calls.incrementAndGet();
            return new MetricSample(1L);
        });
        try {
            RuntimeSwitch.configure(true, true, "");
            RuntimeSwitch.setEnabled(false);
            recorder.start(3600); // the "first sample at start" is skipped while closed
            assertEquals(0, calls.get(), "the start-of-recorder sample was taken while closed");
            recorder.sampleOnce();
            recorder.sampleOnce();
            assertEquals(0, calls.get(), "samples were taken while closed");

            assertTrue(RuntimeSwitch.setEnabled(true));
            recorder.sampleOnce();
            assertEquals(1, calls.get(), "sampling did not resume when the gate opened");

            RuntimeSwitch.setEnabled(false);
            int retained = recorder.sampleCount();
            recorder.sampleOnce();
            assertEquals(retained, recorder.sampleCount(), "history changed while closed");
            assertEquals(1, retained, "the retained history must be kept");
        } finally {
            recorder.stop();
            recorder.clear();
            recorder.resetCollector();
        }
    }
}
