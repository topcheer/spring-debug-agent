package com.debugagent.inspector;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.LdapContextSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The LDAP defect the leader found on the demo (present since v0.7.0, where the inspector and the demo's
 * LDAP config came in together): Spring Boot's auto-configured ContextSource (localhost:389, no base)
 * sat in the context next to the application's own, and the inspector took the first by name - the
 * Boot default - so the directory search never reached the application's directory and the error said
 * only "localhost:389". The inspector now follows the application's LdapTemplate, then @Primary, then the
 * first, names the bean it took, and says "connection refused" when nothing listens.
 */
class LdapInspectorContextSourceResolutionTest {

    private static LdapContextSource source(String url, String base) {
        LdapContextSource source = new LdapContextSource();
        source.setUrl(url);
        source.setBase(base);
        source.setUserDn("cn=admin," + base);
        source.setPassword("secret");
        source.setPooled(true);
        source.afterPropertiesSet();
        return source;
    }

    @Test
    void theSourceTheApplicationsLdapTemplateUsesWinsOverBootSDefault() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("ldapContextSource", LdapContextSource.class, () -> source("ldap://localhost:389", ""));
            ctx.registerBean("appContextSource", LdapContextSource.class, () -> source("ldap://localhost:8389", "dc=example,dc=com"));
            ctx.registerBean("ldapTemplate", LdapTemplate.class,
                    () -> new LdapTemplate(ctx.getBean("appContextSource", LdapContextSource.class)));
            ctx.refresh();
            LdapInspector inspector = new LdapInspector();
            inspector.setApplicationContext(ctx);

            LdapInspector.ResolvedContextSource resolved = LdapInspector.resolveContextSource(ctx);
            assertEquals(ctx.getBean("appContextSource"), resolved.source());
            assertEquals("ldapTemplate.contextSource", resolved.origin());

            Map<String, Object> info = inspector.getLdapContextSourceInfo();
            assertEquals("ldapTemplate.contextSource", info.get("contextSourceBean"));
            assertEquals(List.of("ldap://localhost:8389"), info.get("urls"));
            assertEquals("dc=example,dc=com", info.get("baseDn"));
            assertEquals(true, info.get("connectionPooling"));
        }
    }

    @Test
    void withoutATemplateThePrimarySourceWinsElseTheFirstName() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("aDefault", LdapContextSource.class, () -> source("ldap://localhost:389", ""));
            ctx.registerBean("zPrimary", LdapContextSource.class, () -> source("ldap://localhost:8389", "dc=example,dc=com"),
                    bd -> bd.setPrimary(true));
            ctx.refresh();
            LdapInspector.ResolvedContextSource resolved = LdapInspector.resolveContextSource(ctx);
            assertEquals(ctx.getBean("zPrimary"), resolved.source());
            assertEquals("zPrimary", resolved.origin());
        }
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("aFirst", LdapContextSource.class, () -> source("ldap://localhost:389", ""));
            ctx.registerBean("bSecond", LdapContextSource.class, () -> source("ldap://localhost:8389", "dc=example,dc=com"));
            ctx.refresh();
            assertEquals("aFirst", LdapInspector.resolveContextSource(ctx).origin());
        }
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();
            assertNull(LdapInspector.resolveContextSource(ctx));
        }
    }

    @Test
    void aRefusedConnectionSaysSoWithTheUrl() throws Exception {
        String hint = LdapInspector.connectHint(
                new RuntimeException("search failed", new java.net.ConnectException("Connection refused")), List.of("ldap://localhost:1"));
        assertTrue(hint.contains("connection refused") && hint.contains("ldap://localhost:1"), hint);
        assertTrue(LdapInspector.connectHint(
                new java.net.UnknownHostException("nope.example"), List.of("ldap://nope.example:389")).contains("unknown host"));

        // the real search against a port nothing listens on: the answer names the cause and the url
        int closedPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            closedPort = probe.getLocalPort();   // closed again by the try-with-resources
        }
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("ldapContextSource", LdapContextSource.class, () -> source("ldap://localhost:" + closedPort, "dc=example,dc=com"));
            ctx.refresh();
            LdapInspector inspector = new LdapInspector();
            inspector.setApplicationContext(ctx);
            // omitted base and filter take their defaults and reach the connect step - no null-pointer answer
            List<Map<String, Object>> answer = inspector.searchLdapDirectory(null, null, 5);
            String text = answer.toString();
            assertTrue(text.contains("connection refused"), text);
            assertTrue(text.contains("ldap://localhost:" + closedPort), text);
            assertTrue(text.contains("ConnectException"), text);
        }
    }

    /** A context with only Boot's default source answers the old way about it: localhost:389, no base. */
    @Test
    void theDefaultSourceIsReportedAsSuch() throws Exception {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("ldapContextSource", LdapContextSource.class, () -> source("ldap://localhost:389", ""));
            ctx.refresh();
            LdapInspector inspector = new LdapInspector();
            inspector.setApplicationContext(ctx);
            Map<String, Object> info = inspector.getLdapContextSourceInfo();
            assertEquals(List.of("ldap://localhost:389"), info.get("urls"));
            assertEquals("ldapContextSource", info.get("contextSourceBean"));
        }
    }
}
