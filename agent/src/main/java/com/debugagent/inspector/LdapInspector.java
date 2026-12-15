package com.debugagent.inspector;

import com.debugagent.tool.ToolTimeouts;
import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.env.Environment;

import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.directory.*;
import java.lang.reflect.Method;
import java.util.*;

/**
 * LDAP diagnostic tools.
 * Inspects Spring Security LDAP / Spring LDAP configuration: ContextSource,
 * LdapTemplate, user/group search, bind authentication, and connection pooling.
 * Conditional on Spring LDAP (org.springframework.ldap.core.LdapTemplate) being on classpath.
 */
public class LdapInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    // ================================================================
    //  LDAP context source / connection info
    // ================================================================

    @DebugTool(description = "LDAP ContextSource configuration.")
    public Map<String, Object> getLdapContextSourceInfo() {
        Map<String, Object> result = new LinkedHashMap<>();

        // The application's own ContextSource (its LdapTemplate's, else @Primary, else the first)
        ResolvedContextSource resolved = resolveContextSource(ctx);
        Object contextSource = resolved == null ? null : resolved.source();
        if (contextSource == null) {
            result.put("status", "not_configured");
            result.put("hint", "No Spring LDAP ContextSource bean found. "
                    + "Add spring-ldap-core and configure spring.ldap.* properties.");
            return result;
        }
        result.put("contextSourceBean", resolved.origin());

        result.put("contextSourceClass", contextSource.getClass().getSimpleName());

        // Extract common properties via reflection
        try {
            // getUrls() / getLdapUrl()
            List<String> urls = urlsOf(contextSource);   // getUrls(), else getLdapUrl()
            if (!urls.isEmpty()) {
                result.put("urls", urls);
            }
        } catch (Exception ignored) {}

        // Base DN
        Object baseDn = ReflectionHelper.invokeMethod(contextSource, "getBaseLdapPath");
        if (baseDn == null) {
            baseDn = ReflectionHelper.invokeMethod(contextSource, "getBase");
        }
        if (baseDn != null) {
            result.put("baseDn", baseDn.toString());
        }

        // User DN
        Object userDn = ReflectionHelper.invokeMethod(contextSource, "getUserDn");
        if (userDn != null) {
            result.put("userDn", userDn.toString());
        }

        // Password (masked)
        Object password = ReflectionHelper.invokeMethod(contextSource, "getPassword");
        result.put("hasPassword", password != null);

        // Authentication type
        try {
            // authenticationSource or authenticationStrategy
            Object authSource = ReflectionHelper.invokeMethod(contextSource, "getAuthenticationSource");
            if (authSource != null) {
                result.put("authenticationSource", authSource.getClass().getSimpleName());
            }
        } catch (Exception ignored) {}

        // Anonymous read-only
        Object anonymousReadOnly = ReflectionHelper.invokeMethod(contextSource, "isAnonymousReadOnly");
        if (anonymousReadOnly != null) {
            result.put("anonymousReadOnly", anonymousReadOnly);
        }

        // Pooled
        Object pooled = ReflectionHelper.invokeMethod(contextSource, "isPooled");
        if (pooled != null) {
            result.put("connectionPooling", pooled);
        }

        // Referral
        try {
            Method getReferral = ReflectionHelper.findMethod(contextSource.getClass(), "getReferral");
            if (getReferral != null) {
                getReferral.setAccessible(true);
                result.put("referral", getReferral.invoke(contextSource));
            }
        } catch (Exception ignored) {}

        // Spring Boot spring.ldap.* properties
        Environment env = ctx.getEnvironment();
        Map<String, String> springLdapProps = new LinkedHashMap<>();
        String[] propNames = {
                "spring.ldap.urls", "spring.ldap.base", "spring.ldap.username",
                "spring.ldap.password", "spring.ldap.base-env.java.naming.security.authentication",
                "spring.ldap.base-env.java.naming.referral"
        };
        for (String p : propNames) {
            String val = env.getProperty(p);
            if (val != null) {
                if (SensitiveDataMasker.isSensitiveKey(p)) {
                    springLdapProps.put(p, SensitiveDataMasker.REDACTED);
                } else {
                    springLdapProps.put(p, SensitiveDataMasker.redactString(val));
                }
            }
        }
        if (!springLdapProps.isEmpty()) {
            result.put("springLdapProperties", springLdapProps);
        }

        return result;
    }

    // ================================================================
    //  LDAP bind / authentication test
    // ================================================================

    @DebugTool(description = "Result of an LDAP bind with the configured ContextSource: success or the error.")
    public Map<String, Object> testLdapBind(
            @ToolParam(description = "DN to bind as; omitted: the ContextSource credentials.") String bindDn,
            @ToolParam(description = "Test bind password.") String password
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            ResolvedContextSource resolvedSource = resolveContextSource(ctx);
            Object contextSource = resolvedSource == null ? null : resolvedSource.source();
            if (contextSource == null) {
                result.put("status", "no_context_source");
                result.put("error", "No ContextSource bean found");
                return result;
            }

            long start = System.currentTimeMillis();

            // Get a read-only context (tests connectivity + bind)
            Method getReadOnly = ReflectionHelper.findMethod(contextSource.getClass(), "getReadOnlyContext");
            Method getReadWrite = ReflectionHelper.findMethod(contextSource.getClass(), "getReadWriteContext");

            Object dirContext;
            if (getReadOnly != null) {
                getReadOnly.setAccessible(true);
                dirContext = ToolTimeouts.callWithTimeoutSeconds(
                        ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "LDAP bind",
                        () -> getReadOnly.invoke(contextSource));
                result.put("contextType", "readOnly");
            } else if (getReadWrite != null) {
                getReadWrite.setAccessible(true);
                dirContext = ToolTimeouts.callWithTimeoutSeconds(
                        ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "LDAP bind",
                        () -> getReadWrite.invoke(contextSource));
                result.put("contextType", "readWrite");
            } else {
                result.put("status", "no_context_method");
                result.put("error", "Could not find getReadOnlyContext or getReadWriteContext method");
                return result;
            }

            long duration = System.currentTimeMillis() - start;
            result.put("status", "success");
            result.put("bindDurationMs", duration);

            // Get context environment details
            try {
                Method getEnv = dirContext.getClass().getMethod("getEnvironment");
                @SuppressWarnings("unchecked")
                Hashtable<Object, Object> env = (Hashtable<Object, Object>) getEnv.invoke(dirContext);
                Map<String, Object> safeEnv = new LinkedHashMap<>();
                for (Map.Entry<Object, Object> e : env.entrySet()) {
                    String key = String.valueOf(e.getKey());
                    String val = String.valueOf(e.getValue());
                    if (SensitiveDataMasker.isSensitiveKey(key)) {
                        safeEnv.put(key, SensitiveDataMasker.REDACTED);
                    } else {
                        safeEnv.put(key, SensitiveDataMasker.redactString(val));
                    }
                }
                result.put("contextEnvironment", safeEnv);
            } catch (Exception ignored) {}

            // Close the context
            try {
                Method close = dirContext.getClass().getMethod("close");
                close.invoke(dirContext);
            } catch (Exception ignored) {}

        } catch (Exception e) {
            result.put("status", "failed");
            result.put("error", ReflectionHelper.describe(e));

            // Root cause analysis
            Throwable cause = e.getCause();
            if (cause != null) {
                result.put("rootCause", ReflectionHelper.describe(cause));

                String msg = cause.getMessage();
                if (msg != null) {
                    if (msg.contains("Connection refused") || msg.contains("communication")) {
                        result.put("hint", "LDAP server is not reachable. Check URL, port, firewall, "
                                + "and whether the LDAP service is running.");
                    } else if (msg.contains("InvalidCredentials") || msg.contains("error code 49")) {
                        result.put("hint", "Bind DN or password is incorrect. Verify the credentials "
                                + "in spring.ldap.username/password or ContextSource configuration.");
                    } else if (msg.contains("timeout")) {
                        result.put("hint", "Connection timeout. The LDAP server did not respond "
                                + "within the timeout period. Check network latency or increase timeout.");
                    } else if (msg.contains("SSL") || msg.contains("trust")) {
                        result.put("hint", "SSL/TLS issue. If using LDAPS (port 636), ensure the server "
                                + "certificate is trusted in the JVM truststore.");
                    }
                }
            }
        }

        return result;
    }

    // ================================================================
    //  User/group search filter inspection
    // ================================================================

    @DebugTool(description = "LDAP user and group search configuration: search bases, search filters, user DN patterns, group role attributes.")
    public Map<String, Object> getLdapSearchConfig() {
        Map<String, Object> result = new LinkedHashMap<>();

        // User Search
        try {
            Object userSearch = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.security.ldap.search.FilterBasedLdapUserSearch");
            if (userSearch == null) {
                userSearch = ReflectionHelper.getFirstBeanOfType(ctx,
                        "org.springframework.ldap.core.support.AbstractLdapName");
            }

            if (userSearch != null) {
                Map<String, Object> usInfo = new LinkedHashMap<>();
                usInfo.put("class", userSearch.getClass().getSimpleName());

                // getSearchBase
                Object searchBase = ReflectionHelper.invokeMethod(userSearch, "getSearchBase");
                if (searchBase == null) {
                    searchBase = ReflectionHelper.getFieldValue(userSearch, "searchBase");
                }
                if (searchBase != null) {
                    usInfo.put("userSearchBase", searchBase.toString());
                }

                // getSearchFilter
                Object searchFilter = ReflectionHelper.getFieldValue(userSearch, "searchFilter");
                if (searchFilter != null) {
                    usInfo.put("userSearchFilter", searchFilter.toString());
                }

                result.put("userSearch", usInfo);
            }
        } catch (Exception ignored) {}

        // BindAuthenticator / PasswordComparisonAuthenticator
        try {
            Object auth = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.security.ldap.authentication.BindAuthenticator");
            if (auth == null) {
                auth = ReflectionHelper.getFirstBeanOfType(ctx,
                        "org.springframework.security.ldap.authentication.PasswordComparisonAuthenticator");
            }
            if (auth != null) {
                Map<String, Object> authInfo = new LinkedHashMap<>();
                authInfo.put("class", auth.getClass().getSimpleName());

                // getUserDnPatterns
                Object patterns = ReflectionHelper.invokeMethod(auth, "getUserDnPatterns");
                if (patterns instanceof String[]) {
                    authInfo.put("userDnPatterns", Arrays.asList((String[]) patterns));
                }

                result.put("authenticator", authInfo);
            }
        } catch (Exception ignored) {}

        // LdapAuthoritiesPopulator
        try {
            Object populator = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.security.ldap.userdetails.DefaultLdapAuthoritiesPopulator");
            if (populator != null) {
                Map<String, Object> popInfo = new LinkedHashMap<>();
                popInfo.put("class", populator.getClass().getSimpleName());

                Object groupSearchBase = ReflectionHelper.invokeMethod(populator, "getGroupSearchBase");
                if (groupSearchBase == null) {
                    groupSearchBase = ReflectionHelper.getFieldValue(populator, "groupSearchBase");
                }
                if (groupSearchBase != null) {
                    popInfo.put("groupSearchBase", groupSearchBase.toString());
                }

                Object groupRoleAttr = ReflectionHelper.invokeMethod(populator, "getGroupRoleAttribute");
                if (groupRoleAttr != null) {
                    popInfo.put("groupRoleAttribute", groupRoleAttr.toString());
                }

                Object searchSubtree = ReflectionHelper.invokeMethod(populator, "isSearchSubtree");
                if (searchSubtree != null) {
                    popInfo.put("searchSubtree", searchSubtree);
                }

                result.put("authoritiesPopulator", popInfo);
            }
        } catch (Exception ignored) {}

        // LdapTemplate query info
        try {
            Object template = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.ldap.core.LdapTemplate");
            if (template != null) {
                result.put("ldapTemplatePresent", true);
                Object countLimit = ReflectionHelper.invokeMethod(template, "getCountLimit");
                if (countLimit != null) {
                    result.put("countLimit", countLimit);
                }
            }
        } catch (Exception ignored) {}

        if (result.isEmpty()) {
            result.put("status", "no_ldap_security_config");
            result.put("hint", "No Spring Security LDAP search/authenticator beans found. "
                    + "Configure LdapAuthenticationProvider with user-search-base and user-search-filter.");
        }

        return result;
    }

    // ================================================================
    //  LDAP search / directory query
    // ================================================================

    @DebugTool(description = "Entries of the LDAP directory under a base DN matching a filter: DN, attributes, object classes.")
    public List<Map<String, Object>> searchLdapDirectory(
            @ToolParam(description = "Relative base, e.g. 'ou=users'; omitted: the source's base.") String searchBase,
            @ToolParam(description = "LDAP filter, e.g. '(uid=john*)'; omitted: all.") String filter,
            @ToolParam(description = "Max results to return (default 20).") Integer maxResults
    ) {
        List<Map<String, Object>> entries = new ArrayList<>();
        int limit = maxResults != null ? Math.min(Math.max(maxResults, 1), 50) : 20;
        List<String> urls = new ArrayList<>();
        // An omitted base searches from the source's own base (an empty name); an omitted filter is "all".
        String base = searchBase == null || searchBase.isBlank() ? "" : searchBase;
        String ldapFilter = filter == null || filter.isBlank() ? "(objectClass=*)" : filter;
        ResolvedContextSource resolved = null;

        try {
            resolved = resolveContextSource(ctx);
            Object contextSource = resolved == null ? null : resolved.source();
            if (contextSource == null) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "No ContextSource bean found");
                entries.add(err);
                return entries;
            }
            urls = urlsOf(contextSource);

            Method getReadOnly = ReflectionHelper.findMethod(contextSource.getClass(), "getReadOnlyContext");
            if (getReadOnly == null) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "Could not obtain a DirContext from ContextSource");
                entries.add(err);
                return entries;
            }
            getReadOnly.setAccessible(true);
            DirContext dirContext = ToolTimeouts.callWithTimeoutSeconds(
                    ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "LDAP search",
                    () -> (DirContext) getReadOnly.invoke(contextSource));

            try {
                SearchControls controls = new SearchControls();
                controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
                controls.setCountLimit(limit);
                controls.setTimeLimit(ToolTimeouts.DEFAULT_READ_TIMEOUT_MS);

                NamingEnumeration<SearchResult> results = ToolTimeouts.callWithTimeoutSeconds(
                        ToolTimeouts.DEFAULT_IO_TIMEOUT_SECONDS, "LDAP search",
                        () -> dirContext.search(base, ldapFilter, controls));

                try {
                while (results.hasMore() && entries.size() < limit) {
                    SearchResult sr = results.next();
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("dn", sr.getNameInNamespace());

                    Attributes attrs = sr.getAttributes();
                    Map<String, Object> attrMap = new LinkedHashMap<>();
                    NamingEnumeration<? extends Attribute> attrEnum = attrs.getAll();
                    while (attrEnum.hasMore()) {
                        Attribute attr = attrEnum.next();
                        String attrId = attr.getID();
                        if (SensitiveDataMasker.isSensitiveKey(attrId)) {
                            attrMap.put(attrId, SensitiveDataMasker.REDACTED);
                            continue;
                        }
                        List<String> values = new ArrayList<>();
                        NamingEnumeration<?> valEnum = attr.getAll();
                        while (valEnum.hasMore()) {
                            String val = SensitiveDataMasker.redactString(String.valueOf(valEnum.next()));
                            if (val.length() > 200) val = val.substring(0, 200) + "...";
                            values.add(val);
                        }
                        attrMap.put(attrId, values.size() == 1 ? values.get(0) : values);
                    }
                    entry.put("attributes", attrMap);
                    entries.add(entry);
                }
                } catch (javax.naming.SizeLimitExceededException limitHit) {
                    // the directory stopped at max_results: say so, it is not a failure
                    Map<String, Object> note = new LinkedHashMap<>();
                    note.put("note", "result cut at max_results=" + limit + "; raise it (up to 50) or narrow the filter");
                    entries.add(note);
                }
            } finally {
                try { dirContext.close(); } catch (Exception ignored) {}
            }

            if (entries.isEmpty()) {
                Map<String, Object> note = new LinkedHashMap<>();
                note.put("note", "No entries found matching filter '" + ldapFilter + "' under '"
                        + (base.isEmpty() ? "the source's base" : base) + "'");
                entries.add(note);
            }

        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", ReflectionHelper.describe(e));
            if (root != e) {
                err.put("rootCause", root.getClass().getName() + ": " + root.getMessage());
            }
            String hint = connectHint(root, urls);
            if (hint == null && root instanceof javax.naming.NamingException && String.valueOf(root.getMessage()).contains("error code 32")) {
                Object sourceBase = resolved == null ? null : ReflectionHelper.invokeMethod(resolved.source(), "getBaseLdapPath");
                hint = "the search base does not exist" + (sourceBase == null || String.valueOf(sourceBase).isBlank()
                        ? "" : " under the source's base '" + sourceBase + "': search_base is relative to it (e.g. 'ou=users')");
            }
            if (hint != null) {
                err.put("hint", hint);
            }
            if (!urls.isEmpty()) {
                err.put("urls", urls);
            }
            entries.add(err);
        }

        return entries;
    }

    /** The urls of a ContextSource (getUrls() / getLdapUrl()), as strings; empty when it does not say. */
    static List<String> urlsOf(Object contextSource) {
        List<String> urls = new ArrayList<>();
        try {
            Object raw = ReflectionHelper.invokeMethod(contextSource, "getUrls");
            if (raw == null) {
                raw = ReflectionHelper.invokeMethod(contextSource, "getLdapUrl");
            }
            if (raw instanceof Object[] array) {
                for (Object u : array) {
                    urls.add(String.valueOf(u));
                }
            } else if (raw != null) {
                urls.add(String.valueOf(raw));
            }
        } catch (Exception ignored) {
            // a source that does not expose its urls: the answer goes without them
        }
        return urls;
    }

    /**
     * Why a search could not reach the directory, in words: a refused connection is the usual case (the
     * source's default is localhost:389) and "localhost:389" alone did not tell the model that.
     */
    static String connectHint(Throwable root, List<String> urls) {
        String where = urls.isEmpty() ? "" : " " + String.join(", ", urls);
        for (Throwable t = root; t != null; t = t.getCause()) {
            if (t instanceof java.net.ConnectException) {
                return "connection refused: nothing listens on" + where + " - the application's LDAP source"
                        + " points there; is the directory running, or is this the auto-configured default"
                        + " (spring.ldap.urls) rather than the application's own?";
            }
            if (t instanceof java.net.UnknownHostException) {
                return "unknown host:" + where + " - check the url of the application's LDAP source";
            }
        }
        return null;
    }

    /** A ContextSource with the bean (or template bean) it came from. */
    record ResolvedContextSource(Object source, String origin) {}

    /**
     * The application's own ContextSource when the context has several: the one an LdapTemplate uses
     * first, then a @Primary one, then the first by name. Boot's auto-configured default (localhost:389)
     * and the application's own can coexist; following the template picks the one the application
     * actually queries with.
     */
    static ResolvedContextSource resolveContextSource(ApplicationContext ctx) {
        Class<?> templateClass = ReflectionHelper.resolveClass("org.springframework.ldap.core.LdapTemplate", ctx);
        if (templateClass != null) {
            for (String name : beanNames(ctx, templateClass)) {
                Object source = ReflectionHelper.invokeMethod(ctx.getBean(name), "getContextSource");
                if (source != null) {
                    return new ResolvedContextSource(source, name + ".contextSource");
                }
            }
        }
        Class<?> sourceClass = ReflectionHelper.resolveClass("org.springframework.ldap.core.ContextSource", ctx);
        if (sourceClass == null) {
            return null;
        }
        List<String> names = beanNames(ctx, sourceClass);
        org.springframework.beans.factory.config.ConfigurableListableBeanFactory factory =
                ctx instanceof org.springframework.context.ConfigurableApplicationContext configurable
                        ? configurable.getBeanFactory() : null;
        for (String name : names) {
            try {
                if (factory != null && factory.containsBeanDefinition(name) && factory.getBeanDefinition(name).isPrimary()) {
                    return new ResolvedContextSource(ctx.getBean(name), name);
                }
            } catch (Exception ignored) {
                // a bean definition the factory will not tell about: try the next one
            }
        }
        return names.isEmpty() ? null : new ResolvedContextSource(ctx.getBean(names.get(0)), names.get(0));
    }

    private static List<String> beanNames(ApplicationContext ctx, Class<?> type) {
        List<String> names = new ArrayList<>();
        try {
            names.addAll(Arrays.asList(ctx.getBeanNamesForType(type)));
        } catch (Exception e) {
            return names;
        }
        Collections.sort(names);
        return names;
    }

    // ================================================================
    //  LDAP connection pool stats
    // ================================================================

    @DebugTool(description = "LDAP connection pool statistics: active connections, idle connections, total connections, and pool configuration (timeout, max size).")
    public Map<String, Object> getLdapConnectionPoolStats() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Check if pooling is enabled
        String poolEnabled = System.getProperty("com.sun.jndi.ldap.connect.pool", "false");
        result.put("poolingEnabled", "true".equalsIgnoreCase(poolEnabled));

        // Pool configuration from system properties
        Map<String, String> poolConfig = new LinkedHashMap<>();
        String[] poolProps = {
                "com.sun.jndi.ldap.connect.pool.protocol", "com.sun.jndi.ldap.connect.pool.authentication",
                "com.sun.jndi.ldap.connect.pool.timeout", "com.sun.jndi.ldap.connect.pool.maxsize",
                "com.sun.jndi.ldap.connect.pool.prefsize", "com.sun.jndi.ldap.connect.pool.initsize"
        };
        for (String p : poolProps) {
            String val = System.getProperty(p);
            if (val != null) {
                poolConfig.put(p.replace("com.sun.jndi.ldap.connect.pool.", ""), val);
            }
        }

        // Defaults if not set
        if (poolConfig.isEmpty()) {
            poolConfig.put("maxsize", "0 (unlimited)");
            poolConfig.put("prefsize", "0 (no preferred size)");
            poolConfig.put("timeout", "0 (no timeout)");
        }
        result.put("poolConfig", poolConfig);

        // Check ContextSource pool setting
        try {
            ResolvedContextSource resolved = resolveContextSource(ctx);
            if (resolved != null) {
                Object pooled = ReflectionHelper.invokeMethod(resolved.source(), "isPooled");
                if (pooled != null) {
                    result.put("contextSourcePooled", pooled);
                }
            }
        } catch (Exception ignored) {}

        // Check Spring Boot LDAP pool config
        Environment env = ctx.getEnvironment();
        Map<String, String> springPool = new LinkedHashMap<>();
        if (env.getProperty("spring.ldap.urls") != null) {
            // spring.ldap.* is basic config
        }
        String poolDebug = System.getProperty("com.sun.jndi.ldap.connect.pool.debug");
        if (poolDebug != null) {
            result.put("poolDebug", poolDebug);
        }

        if (!"true".equalsIgnoreCase(poolEnabled)) {
            result.put("hint", "LDAP connection pooling is disabled. Enable with JVM property "
                    + "-Dcom.sun.jndi.ldap.connect.pool=true for production use.");
        }

        return result;
    }
}
