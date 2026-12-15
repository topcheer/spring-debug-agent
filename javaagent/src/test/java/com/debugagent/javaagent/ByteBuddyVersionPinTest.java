package com.debugagent.javaagent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * M10: one source for the ByteBuddy version. The fat JAR packages the javaagent module's {@code byte-buddy}
 * dependency; the agent module (a self-contained POM, published on its own) and the root pom's
 * {@code byte-buddy.version} property, which the javaagent module inherits, must all name the same version -
 * in M8 to M9 the javaagent POM had its own literal, and bumping the root property changed nothing in the JAR.
 * Pins: root property == agent POM's byte-buddy and byte-buddy-agent == javaagent POM's reference
 * ({@code ${byte-buddy.version}}) == the versions inside the shaded JAR.
 */
class ByteBuddyVersionPinTest {

    private static final Path ROOT_POM = Paths.get("..", "pom.xml");
    private static final Path AGENT_POM = Paths.get("..", "agent", "pom.xml");
    private static final Path JAVAAGENT_POM = Paths.get("pom.xml");

    @Test
    void rootPropertyAgentPomAndShadedJarNameTheSameByteBuddyVersion() throws Exception {
        String root = property(ROOT_POM, "byte-buddy.version");
        assertNotNull(root, "the root pom's byte-buddy.version property");
        assertTrue(root.matches("\\d+\\.\\d+\\.\\d+"), "a release version: " + root);

        for (String artifact : List.of("byte-buddy", "byte-buddy-agent")) {
            assertEquals(root, dependencyVersion(AGENT_POM, artifact),
                    "agent/pom.xml is self-contained and writes the version out: " + artifact);
        }
        assertEquals("${byte-buddy.version}", dependencyVersion(JAVAAGENT_POM, "byte-buddy"),
                "javaagent/pom.xml takes the version from the root property, no literal of its own");

        ConflictHostFixture.requireShadedJar();
        try (JarFile jar = new JarFile(ConflictHostFixture.JAR.toFile())) {
            for (String artifact : List.of("byte-buddy", "byte-buddy-agent")) {
                JarEntry entry = jar.getJarEntry("META-INF/maven/net.bytebuddy/" + artifact + "/pom.properties");
                assertNotNull(entry, "the shaded JAR carries " + artifact + "'s pom.properties");
                String properties = new String(read(jar, entry), StandardCharsets.US_ASCII);
                assertTrue(properties.contains("version=" + root),
                        "the JAR packages " + artifact + " " + root + ":\n" + properties);
            }
        }
    }

    private static String property(Path pom, String name) throws IOException {
        String text = Files.readString(pom);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<" + java.util.regex.Pattern.quote(name) + ">([^<]+)</" + java.util.regex.Pattern.quote(name) + ">")
                .matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    /** The version element of the first {@code <dependency>} for the artifact in the POM, as written. */
    private static String dependencyVersion(Path pom, String artifact) throws IOException {
        String text = Files.readString(pom);
        int at = text.indexOf("<artifactId>" + artifact + "</artifactId>");
        if (at < 0) {
            fail(pom + " has no dependency on " + artifact);
        }
        int versionAt = text.indexOf("<version>", at);
        int end = text.indexOf("</version>", versionAt);
        assertTrue(versionAt > 0 && end > versionAt && versionAt - at < 400, "a <version> right after " + artifact);
        return text.substring(versionAt + "<version>".length(), end).trim();
    }

    private static byte[] read(JarFile jar, JarEntry entry) throws IOException {
        try (InputStream in = jar.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }
}
