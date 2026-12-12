package com.debugagent.autoconfigure;

import com.debugagent.inspector.RequestCaptureFilter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientIpTrustedProxiesTest {

    private final Function<String, String> savedEnv = DebugAgentProperties.envReader;

    @AfterEach
    void restoreState() {
        DebugAgentProperties.envReader = savedEnv;
        AgentRequestGuard.resetTrustedProxies();
    }

    private static final HttpServlet OK_SERVLET = new HttpServlet() {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws java.io.IOException {
            resp.setStatus(200);
            resp.getWriter().write("ok");
        }
    };

    private static int runChat(AgentRequestFilter filter, String remoteAddr, String xff, String xRealIp) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/agent/api/chat");
        req.setRemoteAddr(remoteAddr);
        req.setContentType("application/json");
        req.setContent("{\"message\":\"hi\"}".getBytes(StandardCharsets.UTF_8));
        if (xff != null) {
            req.addHeader("X-Forwarded-For", xff);
        }
        if (xRealIp != null) {
            req.addHeader("X-Real-IP", xRealIp);
        }
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(req, resp, new MockFilterChain(OK_SERVLET));
        return resp.getStatus();
    }

    @Test
    void noHeaderUsesNormalizedPeerAddressIncludingIpv6BracketsPortAndZone() {
        assertEquals("198.51.100.7", AgentRequestGuard.clientIp(null, "198.51.100.7:4444"));
        assertEquals("203.0.113.10", AgentRequestGuard.clientIp(null, "203.0.113.10"));
        assertEquals("::1", AgentRequestGuard.clientIp(null, "[::1]:1234"));
        assertEquals("fe80::1", AgentRequestGuard.clientIp(null, "[fe80::1%eth0]:1234"));
        assertEquals("fe80::1", AgentRequestGuard.clientIp(null, "fe80::1%en0"));
    }

    @Test
    void untrustedPublicPeerIgnoresSpoofedForwardedFor() {
        assertEquals("203.0.113.50", AgentRequestGuard.clientIp("1.2.3.4", "203.0.113.50"));
        assertEquals("203.0.113.50", AgentRequestGuard.clientIp("1.2.3.4, 5.6.7.8", "203.0.113.50:5555"));
    }

    @Test
    void loopbackAndPrivatePeersWalkRightToLeftSkippingTrustedHops() {
        // Loopback peer, XFF "1.2.3.4, 5.6.7.8" -> rightmost untrusted is 5.6.7.8 (left spoof ignored)
        assertEquals("5.6.7.8", AgentRequestGuard.clientIp("1.2.3.4, 5.6.7.8", "127.0.0.1"));
        assertEquals("5.6.7.8", AgentRequestGuard.clientIp("1.2.3.4, 5.6.7.8", "[::1]:1234"));

        // Private peer 10.0.0.2, XFF "1.2.3.4, 10.0.0.1" -> skips 10.0.0.1 -> 1.2.3.4
        assertEquals("1.2.3.4", AgentRequestGuard.clientIp("1.2.3.4, 10.0.0.1", "10.0.0.2"));
        assertEquals("5.6.7.8", AgentRequestGuard.clientIp("1.2.3.4, 5.6.7.8, 10.0.0.1", "10.0.0.2"));

        // Private ranges: 172.16/12, 192.168/16, fc00::/7, fe80::/10
        assertEquals("198.51.100.9", AgentRequestGuard.clientIp("198.51.100.9, 172.16.5.4", "192.168.1.10"));
        assertEquals("2001:db8::5", AgentRequestGuard.clientIp("[2001:db8::5]:443, fd12::1", "fe80::1%eth0"));

        // Invalid entry stops walk and returns last valid IP
        assertEquals("127.0.0.1", AgentRequestGuard.clientIp("1.2.3.4, not-an-ip", "127.0.0.1"));
        assertEquals("10.0.0.1", AgentRequestGuard.clientIp("1.2.3.4, not-an-ip, 10.0.0.1", "10.0.0.2"));
    }

    @Test
    void filterRateLimitBlocksSpoofedForwardedForAndSeparatesClientsBehindTrustedProxy() throws Exception {
        AgentRequestGuard guard = new AgentRequestGuard("", "*", 4096, 2);
        AgentRequestFilter filter = new AgentRequestFilter(guard, "/agent");

        // 1. Direct public client spoofing different X-Forwarded-For values cannot gain extra quota.
        assertEquals(200, runChat(filter, "203.0.113.55", "1.1.1.1", "9.9.9.1"));
        assertEquals(200, runChat(filter, "203.0.113.55", "2.2.2.2", "9.9.9.2"));
        assertEquals(429, runChat(filter, "203.0.113.55", "3.3.3.3", "9.9.9.3"),
                "untrusted peer spoofing X-Forwarded-For must share one rate-limit bucket");

        // 2. Two distinct clients behind the same trusted proxy each get their own quota.
        assertEquals(200, runChat(filter, "10.0.0.2", "198.51.100.1", null));
        assertEquals(200, runChat(filter, "10.0.0.2", "198.51.100.1", null));
        assertEquals(429, runChat(filter, "10.0.0.2", "198.51.100.1", null));
        // Even if client A spoofs a different left-hand XFF entry, rightmost untrusted is still 198.51.100.1 -> 429!
        assertEquals(429, runChat(filter, "10.0.0.2", "9.9.9.9, 198.51.100.1", null),
                "spoofed left-hand XFF entry must not grant fresh quota behind trusted proxy");
        // Client B behind the same proxy still has its own budget.
        assertEquals(200, runChat(filter, "10.0.0.2", "198.51.100.2", null));
        assertEquals(200, runChat(filter, "10.0.0.2", "198.51.100.2", null));
        assertEquals(429, runChat(filter, "10.0.0.2", "198.51.100.2", null));
    }

    @Test
    void configuredTrustedProxiesAllowlistAndCidrEnableForwardingWhileOtherHeadersAreIgnored() throws Exception {
        // Without allowlist: public proxy 203.0.113.10 is NOT trusted -> returns 203.0.113.10
        assertEquals("203.0.113.10",
                AgentRequestGuard.resolveClientIp("203.0.113.10", "198.51.100.7", ""));

        // With 203.0.113.10 in allowlist -> trusts XFF and returns 198.51.100.7
        assertEquals("198.51.100.7",
                AgentRequestGuard.resolveClientIp("203.0.113.10", "198.51.100.7", "203.0.113.10"));

        // CIDR range (IPv4 and IPv6) skips intermediate trusted proxies from right to left
        assertEquals("198.51.100.7",
                AgentRequestGuard.resolveClientIp("203.0.113.10", "9.9.9.9, 198.51.100.7, 203.0.113.20",
                        "203.0.113.0/24, 2001:db8:1::/48"));
        assertEquals("2001:db8:2::9",
                AgentRequestGuard.resolveClientIp("[2001:db8:1::5]:443", "2001:db8:2::9, 2001:db8:1::8",
                        "2001:db8:1::/48"));

        // X-Real-IP and CF-Connecting-IP are always ignored, even from a trusted loopback peer
        assertEquals("127.0.0.1",
                AgentRequestGuard.resolveClientIp("127.0.0.1",
                        Map.of("X-Real-IP", "198.51.100.99", "CF-Connecting-IP", "198.51.100.88"), ""));
        assertEquals("198.51.100.7",
                AgentRequestGuard.resolveClientIp("203.0.113.10",
                        Map.of("x-forwarded-for", "198.51.100.7", "X-Real-IP", "198.51.100.99"), "203.0.113.10"));

        // Rate limit through AgentRequestFilter honours configured trusted proxies
        AgentRequestGuard guardWithProxy = new AgentRequestGuard("", "*", 4096, 1, "203.0.113.10");
        AgentRequestFilter filterWithProxy = new AgentRequestFilter(guardWithProxy, "/agent");
        assertEquals(200, runChat(filterWithProxy, "203.0.113.10", "198.51.100.1", null));
        assertEquals(429, runChat(filterWithProxy, "203.0.113.10", "198.51.100.1", null));
        assertEquals(200, runChat(filterWithProxy, "203.0.113.10", "198.51.100.2", null));
    }

    @Test
    void trustedProxiesPropertyResolvesPropertyThenEnvThenDefault() {
        DebugAgentProperties.envReader = key -> null;
        assertEquals("", new DebugAgentProperties().getTrustedProxies());

        DebugAgentProperties.envReader = Map.of("DEBUG_AGENT_TRUSTED_PROXIES", "203.0.113.10, 198.51.100.0/24")::get;
        assertEquals("203.0.113.10, 198.51.100.0/24", new DebugAgentProperties().getTrustedProxies());

        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("test", new HashMap<>(Map.of(
                "debug-agent.trusted-proxies", "203.0.113.55"))));
        DebugAgentProperties bound = new Binder(ConfigurationPropertySources.from(sources))
                .bind("debug-agent", DebugAgentProperties.class).get();
        assertEquals("203.0.113.55", bound.getTrustedProxies());
    }

    @Test
    void requestCaptureFilterRecordsClientIpThroughSharedTrustedProxyResolver() throws Exception {
        RequestCaptureFilter.recentRequests.clear();
        AgentRequestGuard.setTrustedProxies("203.0.113.10");
        RequestCaptureFilter captureFilter = new RequestCaptureFilter();

        // Untrusted public peer with spoofed XFF -> records peer IP 203.0.113.99
        MockHttpServletRequest spoofed = new MockHttpServletRequest("GET", "/orders/spoof");
        spoofed.setRemoteAddr("203.0.113.99");
        spoofed.addHeader("X-Forwarded-For", "1.2.3.4");
        captureFilter.doFilter(spoofed, new MockHttpServletResponse(), new MockFilterChain(OK_SERVLET));

        // Trusted public proxy with XFF -> records client IP 198.51.100.7
        MockHttpServletRequest proxied = new MockHttpServletRequest("GET", "/orders/proxied");
        proxied.setRemoteAddr("203.0.113.10");
        proxied.addHeader("X-Forwarded-For", "9.9.9.9, 198.51.100.7");
        captureFilter.doFilter(proxied, new MockHttpServletResponse(), new MockFilterChain(OK_SERVLET));

        Map<String, Object> last = RequestCaptureFilter.recentRequests.peekFirst();
        assertEquals("198.51.100.7", last.get("clientIp"));
        Map<String, Object> prev = RequestCaptureFilter.recentRequests.stream().skip(1).findFirst().orElseThrow();
        assertEquals("203.0.113.99", prev.get("clientIp"));
    }
}
