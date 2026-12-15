package com.debugagent.javaagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M8 old defect 5: the javaagent fat JAR relocates the two libraries it bundles
 * ({@code net.bytebuddy} -> {@code com.debugagent.internal.bytebuddy},
 * {@code com.fasterxml.jackson} -> {@code com.debugagent.internal.jackson}), and
 * {@link AgentClassLoader} - child-first for everything under {@code com.debugagent.internal.} - loads
 * them as the agent's own private copies. This pins the new behaviour:
 *
 * <ul>
 *   <li>the loader rule: a class under {@code com.debugagent.internal.} comes from the agent's own JAR,
 *       the same library under its original name comes from the host (parent-first), so the two never
 *       share a Class object;</li>
 *   <li>the shaded JAR (when it has been built): no class under the original package names, the
 *       relocated ones present, the module's own {@code pom.properties} inside, and the relocated
 *       Jackson / ByteBuddy classes really loadable child-first;</li>
 *   <li>the documented ByteBuddy system properties keep working although the shade plugin relocated the
 *       string constants ByteBuddy reads ({@link JavaAgentBootstrap#mapByteBuddySystemProperties()}).</li>
 * </ul>
 */
class AgentClassLoaderRelocationM8Test {

    private static final Path JAR = ConflictHostFixture.JAR;

    @Test
    void relocatedNamesAreTheAgentsOwnAndOriginalNamesComeFromTheHost(@TempDir Path dir) throws Exception {
        // A stand-in for a relocated library class: compiled into a directory the loader owns.
        Path marker = dir.resolve("com/debugagent/internal/jackson/Marker.java");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, """
                package com.debugagent.internal.jackson;
                public final class Marker { public static final String FROM = "agent"; }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", dir.toString(), marker.toString()),
                "the marker class must compile");

        try (AgentClassLoader agentCL = new AgentClassLoader(new URL[]{dir.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> own = agentCL.loadClass("com.debugagent.internal.jackson.Marker");
            assertSame(agentCL, own.getClassLoader(), "com.debugagent.internal.* is loaded by the agent loader itself");
            assertEquals("agent", own.getField("FROM").get(null));

            // The host's copy of the library keeps its name and stays the parent's: no shared identity.
            Class<?> relocatedNameInHost = agentCL.loadClass("com.fasterxml.jackson.databind.ObjectMapper");
            assertSame(com.fasterxml.jackson.databind.ObjectMapper.class, relocatedNameInHost,
                    "the original name resolves through the parent (the host's Jackson)");
            assertNotSame(own.getClassLoader(), relocatedNameInHost.getClassLoader());
        }
    }

    @Test
    void theBootstrapRulesAreUnchanged() throws Exception {
        // Bootstrap classes stay parent-first: same Class object in the system loader and the agent loader.
        ClassLoader parent = getClass().getClassLoader();
        try (AgentClassLoader agentCL = new AgentClassLoader(new URL[0], parent)) {
            assertSame(JavaAgentBootstrap.class, agentCL.loadClass("com.debugagent.javaagent.JavaAgentBootstrap"));
            assertSame(AgentConfig.class, agentCL.loadClass("com.debugagent.javaagent.AgentConfig"));
            assertSame(String.class, agentCL.loadClass("java.lang.String"), "JDK types stay with the platform loader");
            // A launcher class with nothing in our JAR falls through to the parent as before.
            assertSame(AgentLauncher.class, agentCL.loadClass("com.debugagent.javaagent.AgentLauncher"));
        }
    }

    @Test
    void theDocumentedByteBuddyPropertiesAreMappedOntoTheirRelocatedNames() {
        String relocatedPrefix = "com.debugagent.internal.bytebuddy.";
        String documentedPrefix = "net.bytebuddy.";
        Map<String, String> saved = new HashMap<>();
        try {
            for (String property : JavaAgentBootstrap.BYTE_BUDDY_PROPERTIES) {
                saved.put(documentedPrefix + property, System.getProperty(documentedPrefix + property));
                saved.put(relocatedPrefix + property, System.getProperty(relocatedPrefix + property));
                System.clearProperty(relocatedPrefix + property);
                System.setProperty(documentedPrefix + property, "doc-" + property);
            }
            JavaAgentBootstrap.mapByteBuddySystemProperties();
            for (String property : JavaAgentBootstrap.BYTE_BUDDY_PROPERTIES) {
                assertEquals("doc-" + property, System.getProperty(relocatedPrefix + property),
                        "the documented property must reach the relocated ByteBuddy: " + property);
            }

            // Nothing to map when the documented names are unset; an explicit relocated value is not overridden.
            for (String property : JavaAgentBootstrap.BYTE_BUDDY_PROPERTIES) {
                System.clearProperty(documentedPrefix + property);
                System.clearProperty(relocatedPrefix + property);
            }
            System.setProperty(relocatedPrefix + "experimental", "explicit");
            JavaAgentBootstrap.mapByteBuddySystemProperties();
            assertEquals("explicit", System.getProperty(relocatedPrefix + "experimental"),
                    "an explicit relocated value is not overridden");
            assertNull(System.getProperty(relocatedPrefix + "naming"),
                    "nothing is mapped when the documented name is unset");
        } finally {
            for (Map.Entry<String, String> entry : saved.entrySet()) {
                if (entry.getValue() == null) {
                    System.clearProperty(entry.getKey());
                } else {
                    System.setProperty(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    @Test
    void shadedJarHoldsNoEntryUnderTheOriginalLibraryNames() throws Exception {
        ConflictHostFixture.requireShadedJar();   // fails, never skips, without the shaded JAR (M8 step 3, item 0)
        List<String> originalJackson = new ArrayList<>();
        List<String> originalByteBuddy = new ArrayList<>();
        int relocatedJackson = 0;
        int relocatedByteBuddy = 0;
        List<String> stringsNamingTheOriginalPackages = new ArrayList<>();
        java.util.Set<String> relocatedPropertyConstants = new java.util.TreeSet<>();
        String pomProperties = null;
        String embeddedAgentPomProperties = null;
        try (JarFile jar = new JarFile(JAR.toFile())) {
            for (java.util.Enumeration<JarEntry> e = jar.entries(); e.hasMoreElements(); ) {
                JarEntry entry = e.nextElement();
                String name = entry.getName();
                // The leader's acceptance: no entry of the JAR - class or resource, anywhere, the multi-release
                // directory META-INF/versions included - names one of the two original packages.
                if (name.contains("com/fasterxml/jackson/")) {
                    originalJackson.add(name);
                } else if (name.contains("net/bytebuddy/")) {
                    originalByteBuddy.add(name);
                }
                if (name.endsWith(".class")) {
                    if (name.startsWith("com/debugagent/internal/jackson/")) {
                        relocatedJackson++;
                    } else if (name.startsWith("com/debugagent/internal/bytebuddy/")) {
                        relocatedByteBuddy++;
                    }
                    if (!name.startsWith("com/debugagent/internal/")) {
                        continue;
                    }
                    String constants = new String(read(jar, entry), StandardCharsets.ISO_8859_1);
                    for (String property : JavaAgentBootstrap.BYTE_BUDDY_PROPERTIES) {
                        if (constants.contains("com.debugagent.internal.bytebuddy." + property)
                                && entry.getName().startsWith("com/debugagent/internal/bytebuddy/")) {
                            relocatedPropertyConstants.add(property);
                        }
                    }
                    if (constants.contains("net.bytebuddy.experimental") || constants.contains("net/bytebuddy/")
                            || constants.contains("com/fasterxml/jackson/") || constants.contains("com/fasterxml/jackson/")) {
                        stringsNamingTheOriginalPackages.add(name);
                    }
                } else if (name.equals("META-INF/maven/dev.ggcode/spring-debug-agent-javaagent/pom.properties")) {
                    pomProperties = new String(read(jar, entry), StandardCharsets.US_ASCII);
                } else if (name.equals("META-INF/maven/dev.ggcode/spring-debug-agent/pom.properties")) {
                    embeddedAgentPomProperties = new String(read(jar, entry), StandardCharsets.US_ASCII);
                }
            }
        }
        System.out.println("EVIDENCE jar entries (classes and resources, multi-release included): jackson=" + originalJackson.size()
                + ", bytebuddy=" + originalByteBuddy.size()
                + ", relocated jackson=" + relocatedJackson + ", relocated bytebuddy=" + relocatedByteBuddy
                + ", size=" + Files.size(JAR));
        assertEquals(List.of(), originalJackson, "no Jackson entry (class or resource) may stay under com.fasterxml.jackson");
        assertEquals(List.of(), originalByteBuddy, "no ByteBuddy entry (class or resource) may stay under net.bytebuddy");
        assertTrue(relocatedJackson > 1000, "the relocated Jackson copy: " + relocatedJackson);
        assertTrue(relocatedByteBuddy > 2000, "the relocated ByteBuddy copy: " + relocatedByteBuddy);
        assertEquals(List.of(), stringsNamingTheOriginalPackages,
                "no class name or resource path of the original packages may survive");
        assertEquals(new java.util.TreeSet<>(List.of(JavaAgentBootstrap.BYTE_BUDDY_PROPERTIES)), relocatedPropertyConstants,
                "the ByteBuddy system properties the bootstrap maps must be the ones the JAR really relocated");
        // No version is written down here (the test broke on every version bump while it did). Two states
        // are normal for the fat JAR: at a release the embedded agent equals the javaagent module's own
        // version; on main after a release the agent module is the next SNAPSHOT while the javaagent module,
        // which inherits the root pom, still carries the released version. Everything else is the defect
        // this guard exists for - a stale javaagent/pom.xml that quietly embeds the previous release's agent.
        assertNotNull(pomProperties, "the module's own pom.properties must be inside the fat JAR");
        assertNotNull(embeddedAgentPomProperties, "the embedded agent's pom.properties must be inside the fat JAR");
        assertTrue(pomProperties.contains("artifactId=spring-debug-agent-javaagent"), pomProperties);
        assertTrue(embeddedAgentPomProperties.contains("artifactId=spring-debug-agent"), embeddedAgentPomProperties);
        String moduleVersion = versionOf(pomProperties);
        String agentVersion = versionOf(embeddedAgentPomProperties);
        assertNotNull(moduleVersion, pomProperties);
        assertNotNull(agentVersion, embeddedAgentPomProperties);
        System.out.println("EVIDENCE fat JAR versions: javaagent module " + moduleVersion + ", embedded agent " + agentVersion);
        assertTrue(embeddedAgentVersionIsConsistent(moduleVersion, agentVersion),
                "the fat JAR must embed the agent of its own version (release state) or the next SNAPSHOT of it"
                        + " (main after a release); anything older is a stale javaagent/pom.xml quietly embedding the"
                        + " previous release's agent. Module " + moduleVersion + ", embedded agent " + agentVersion);
    }

    /** The rule of the fat JAR guard: see {@link #embeddedAgentVersionIsConsistent(String, String)}. */
    static boolean embeddedAgentVersionIsConsistent(String moduleVersion, String agentVersion) {
        Version module = Version.parse(moduleVersion);
        Version agent = Version.parse(agentVersion);
        if (module == null || agent == null) {
            return false;
        }
        if (module.equals(agent)) {
            return true;   // release state: the tag's version everywhere
        }
        // main after a release: the agent is the next SNAPSHOT of the released module version.
        return !module.snapshot && agent.snapshot && agent.major == module.major && agent.minor == module.minor
                && agent.patch == module.patch + 1;
    }

    private static final class Version {
        final int major;
        final int minor;
        final int patch;
        final boolean snapshot;

        private Version(int major, int minor, int patch, boolean snapshot) {
            this.major = major;
            this.minor = minor;
            this.patch = patch;
            this.snapshot = snapshot;
        }

        /** {@code x.y.z} or {@code x.y.z-SNAPSHOT}; null for anything else. */
        static Version parse(String text) {
            if (text == null) {
                return null;
            }
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(\\d+)\\.(\\d+)\\.(\\d+)(-SNAPSHOT)?$").matcher(text.trim());
            if (!m.matches()) {
                return null;
            }
            try {
                return new Version(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                        Integer.parseInt(m.group(3)), m.group(4) != null);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Version v && v.major == major && v.minor == minor && v.patch == patch
                    && v.snapshot == snapshot;
        }

        @Override
        public int hashCode() {
            return (major * 31 + minor) * 31 + patch;
        }

        @Override
        public String toString() {
            return major + "." + minor + "." + patch + (snapshot ? "-SNAPSHOT" : "");
        }
    }

    @Test
    void theVersionRuleAcceptsTheReleaseStateAndTheNextSnapshotAndRejectsEverythingElse() {
        // the two normal states
        assertTrue(embeddedAgentVersionIsConsistent("0.18.0", "0.18.0"), "release state: equal versions");
        assertTrue(embeddedAgentVersionIsConsistent("0.18.0", "0.18.1-SNAPSHOT"), "main after a release: next SNAPSHOT");
        assertTrue(embeddedAgentVersionIsConsistent("0.18.1-SNAPSHOT", "0.18.1-SNAPSHOT"), "both the same SNAPSHOT");
        // the defect the guard exists for: an older agent, released or snapshot
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "0.17.0"), "previous release's agent");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "0.17.1-SNAPSHOT"), "older snapshot");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "0.17.2-SNAPSHOT"), "older snapshot, patch higher");
        // other mismatches
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "0.19.0-SNAPSHOT"), "a different minor version");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "1.18.1-SNAPSHOT"), "a different major version");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "0.18.1"), "the next version, released, not a SNAPSHOT");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "0.18.2-SNAPSHOT"), "two patches ahead");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.1-SNAPSHOT", "0.18.2-SNAPSHOT"), "SNAPSHOT module: only equality");
        // not versions
        assertFalse(embeddedAgentVersionIsConsistent("0.18", "0.18.0"), "two components");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", "latest"), "not a version");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0", null), "missing");
        assertFalse(embeddedAgentVersionIsConsistent(null, null), "nothing");
        assertFalse(embeddedAgentVersionIsConsistent("0.18.0-RC1", "0.18.0-RC1"), "a pre-release is not handled: fails closed");
    }

    /** The {@code version} line of a {@code pom.properties} content, or null. */
    private static String versionOf(String pomProperties) {
        for (String line : pomProperties.split("\\R")) {
            if (line.startsWith("version=")) {
                return line.substring("version=".length()).trim();
            }
        }
        return null;
    }

    @Test
    void theWatchPointRegistryIsSharedWithTheHostLoaderWhileTheRestStaysChildFirst() throws Exception {
        ConflictHostFixture.requireShadedJar();   // fails, never skips, without the shaded JAR (M8 step 3, item 0)
        // A parent that holds the agent JAR, like the system class loader of a -javaagent run.
        try (URLClassLoader parent = new URLClassLoader(new URL[]{JAR.toUri().toURL()}, null);
             AgentClassLoader agentCL = new AgentClassLoader(new URL[]{JAR.toUri().toURL()}, parent)) {
            for (String shared : List.of("com.debugagent.internal.inspector.WatchPointHolder",
                    "com.debugagent.internal.inspector.WatchPointRecord",
                    "com.debugagent.internal.inspector.WatchPointHolder$WatchPointInfo")) {
                assertSame(parent.loadClass(shared), agentCL.loadClass(shared),
                        shared + " must be one class in both loaders (the inlined advice writes through the host's, the manager reads through the agent's)");
            }
            // Everything else under com.debugagent.internal. stays the agent's private copy.
            assertNotSame(parent.loadClass("com.debugagent.internal.inspector.WatchContext"),
                    agentCL.loadClass("com.debugagent.internal.inspector.WatchContext"));
        }
    }

    @Test
    void theByteBuddySwitchKeepsItsNameAndTheDocumentedFlagInTheFatJar() throws Exception {
        ConflictHostFixture.requireShadedJar();
        try (JarFile jar = new JarFile(JAR.toFile())) {
            JarEntry holder = jar.getJarEntry("com/debugagent/ByteBuddyMode.class");
            assertNotNull(holder, "com.debugagent.ByteBuddyMode is outside the relocated packages and keeps its name");
            String constants = new String(read(jar, holder), StandardCharsets.ISO_8859_1);
            // The documented flag name is put together from parts at run time. In 0.18.0 and 0.18.1 the name
            // was one string literal, the shade plugin relocated that literal into the agent's private package
            // name, and the documented flag was never read in javaagent mode (M10). So: the parts are there,
            // and neither the folded documented name nor its relocated form is a constant of the class.
            assertTrue(constants.contains("net.") && constants.contains("bytebuddy.") && constants.contains("experimental"),
                    "the documented flag name is assembled from the parts net. / bytebuddy. / experimental");
            for (String forbidden : List.of("net.bytebuddy.experimental", "com.debugagent.internal.bytebuddy.experimental")) {
                assertFalse(hasUtf8Constant(holder, jar, forbidden),
                        "a literal " + forbidden + " in ByteBuddyMode would be relocated by the shade plugin (M10 defect)");
            }
            // The property mapping on the launcher side must not carry the folded documented prefix either.
            JarEntry bootstrap = jar.getJarEntry("com/debugagent/javaagent/JavaAgentBootstrap.class");
            assertNotNull(bootstrap);
            for (String forbidden : List.of("net.bytebuddy.", "net.bytebuddy.experimental",
                    "com.debugagent.internal.bytebuddy.", "com.debugagent.internal.bytebuddy.experimental")) {
                assertFalse(hasUtf8Constant(bootstrap, jar, forbidden),
                        "a literal " + forbidden + " in JavaAgentBootstrap is relocated or already relocated: the"
                                + " mapping would copy the relocated name onto itself (M10 defect)");
            }
            // ... and nowhere else: no relocated copy, and the watch point manager does not name the package.
            assertNull(jar.getJarEntry("com/debugagent/internal/ByteBuddyMode.class"));
            String manager = new String(read(jar, jar.getJarEntry(
                    "com/debugagent/internal/inspector/WatchPointManager.class")), StandardCharsets.ISO_8859_1);
            assertFalse(manager.contains("net.bytebuddy"), "the manager asks ByteBuddyMode instead of naming the package");
        }
    }

    /**
     * Whether the class file's constant pool holds {@code text} as a complete UTF8 constant: a CONSTANT_Utf8
     * entry is the tag 1, the two-byte length, the bytes. A scan can only err towards "present", which is fine
     * for asserting absence.
     */
    private static boolean hasUtf8Constant(JarEntry entry, JarFile jar, String text) throws IOException {
        byte[] bytes = read(jar, entry);
        byte[] needle = text.getBytes(StandardCharsets.UTF_8);
        int length = needle.length;
        for (int i = 0; i + 3 + length <= bytes.length; i++) {
            if (bytes[i] != 1 || ((bytes[i + 1] & 0xff) << 8 | (bytes[i + 2] & 0xff)) != length) {
                continue;
            }
            if (new String(bytes, i + 3, length, StandardCharsets.UTF_8).equals(text)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void theRealRelocatedClassesLoadChildFirst() throws Exception {
        ConflictHostFixture.requireShadedJar();   // fails, never skips, without the shaded JAR (M8 step 3, item 0)
        try (AgentClassLoader agentCL = new AgentClassLoader(new URL[]{JAR.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> jackson = agentCL.loadClass("com.debugagent.internal.jackson.databind.ObjectMapper");
            Class<?> byteBuddy = agentCL.loadClass("com.debugagent.internal.bytebuddy.agent.ByteBuddyAgent");
            assertSame(agentCL, jackson.getClassLoader(), "relocated Jackson is the agent's own copy");
            assertSame(agentCL, byteBuddy.getClassLoader(), "relocated ByteBuddy is the agent's own copy");
            assertNotSame(com.fasterxml.jackson.databind.ObjectMapper.class, jackson);
            // The relocated Jackson works: parse and write with it.
            Object mapper = jackson.getConstructor().newInstance();
            Object tree = jackson.getMethod("readTree", String.class).invoke(mapper, "{\"ok\":[1,2,3]}");
            String written = (String) jackson.getMethod("writeValueAsString", Object.class).invoke(mapper, tree);
            assertEquals("{\"ok\":[1,2,3]}", written);
        }
    }

    private static byte[] read(JarFile jar, JarEntry entry) throws IOException {
        try (InputStream in = jar.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }
}
