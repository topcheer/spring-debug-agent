package com.debugagent.javaagent;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10: the documented ByteBuddy system properties reach the agent's relocated copy - exercised on the shaded
 * JAR's own classes, because that is where it broke. The shade plugin relocates every {@code net.bytebuddy.}
 * string constant, including the ones in the agent's own code: in 0.18.0 and 0.18.1 the mapping read the
 * relocated name and copied it onto itself, and {@code ByteBuddyMode}'s flag constant was relocated too, so
 * {@code -Dnet.bytebuddy.experimental=true} did nothing in javaagent mode (the in-JVM test of the unrelocated
 * classes stayed green throughout). The names are now assembled at run time; these tests load the classes
 * from the JAR and check what they do.
 */
class ByteBuddyPropertiesInFatJarM10Test {

    private static final String DOCUMENTED = "net.bytebuddy.";
    private static final String RELOCATED = "com.debugagent.internal.bytebuddy.";

    @Test
    void theJarMapsEveryDocumentedByteBuddyPropertyOntoItsRelocatedName() throws Exception {
        ConflictHostFixture.requireShadedJar();
        Map<String, String> saved = snapshot();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{ConflictHostFixture.JAR.toUri().toURL()}, null)) {
            Class<?> bootstrap = Class.forName("com.debugagent.javaagent.JavaAgentBootstrap", true, loader);
            Method map = bootstrap.getDeclaredMethod("mapByteBuddySystemProperties");
            map.setAccessible(true);

            System.setProperty(DOCUMENTED + "naming", "m10.Naming");
            System.clearProperty(RELOCATED + "naming");
            System.setProperty(DOCUMENTED + "m10.custom", "custom-value");     // a name ByteBuddy does not know
            System.clearProperty(RELOCATED + "m10.custom");
            System.setProperty(DOCUMENTED + "experimental", "documented");
            System.setProperty(RELOCATED + "experimental", "explicit");

            map.invoke(null);

            assertEquals("m10.Naming", System.getProperty(RELOCATED + "naming"),
                    "the documented name reaches the relocated ByteBuddy (0.18.0/0.18.1: a no-op)");
            assertEquals("custom-value", System.getProperty(RELOCATED + "m10.custom"),
                    "every net.bytebuddy.* property is mapped, not only the ones on a list");
            assertEquals("explicit", System.getProperty(RELOCATED + "experimental"),
                    "a value set directly under the relocated name is not overridden");

            System.clearProperty(RELOCATED + "naming");
            System.clearProperty(DOCUMENTED + "naming");
            map.invoke(null);
            assertNull(System.getProperty(RELOCATED + "naming"), "nothing is mapped when the documented name is unset");
        } finally {
            restore(saved);
        }
    }

    @Test
    void theJarsByteBuddyModeReadsTheDocumentedFlag() throws Exception {
        ConflictHostFixture.requireShadedJar();
        Map<String, String> saved = snapshot();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{ConflictHostFixture.JAR.toUri().toURL()}, null)) {
            Class<?> mode = Class.forName("com.debugagent.ByteBuddyMode", true, loader);
            Field flag = mode.getDeclaredField("EXPERIMENTAL_FLAG");
            flag.setAccessible(true);
            assertEquals("net.bytebuddy.experimental", flag.get(null),
                    "the documented name, not its relocated form (0.18.0/0.18.1 shipped the relocated one)");
            Field maxJava = mode.getDeclaredField("MAX_JAVA");
            assertEquals(28, maxJava.getInt(null), "ByteBuddy 1.18.17 reads class files up to Java 28");

            Method requested = mode.getDeclaredMethod("requested");
            Method warning = mode.getDeclaredMethod("warning", int.class);
            System.clearProperty(RELOCATED + "experimental");
            System.clearProperty(DOCUMENTED + "experimental");
            assertFalse((Boolean) requested.invoke(null), "no flag: not requested");
            String warned = (String) warning.invoke(null, 29);
            assertTrue(warned != null && warned.contains("-Dnet.bytebuddy.experimental=true"),
                    "a JVM newer than ByteBuddy knows is told the documented flag: " + warned);

            System.setProperty(DOCUMENTED + "experimental", "true");
            assertTrue((Boolean) requested.invoke(null), "the documented flag is what counts");
            assertNull(warning.invoke(null, 29), "with the flag there is no warning");

            System.clearProperty(DOCUMENTED + "experimental");
            System.setProperty(RELOCATED + "experimental", "true");
            assertFalse((Boolean) requested.invoke(null), "the relocated name alone does not count for the switch");
        } finally {
            restore(saved);
        }
    }

    private static Map<String, String> snapshot() {
        Map<String, String> saved = new HashMap<>();
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith(DOCUMENTED) || name.startsWith(RELOCATED)) {
                saved.put(name, System.getProperty(name));
            }
        }
        for (String name : saved.keySet()) {
            System.clearProperty(name);
        }
        return saved;
    }

    private static void restore(Map<String, String> saved) {
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith(DOCUMENTED) || name.startsWith(RELOCATED)) {
                System.clearProperty(name);
            }
        }
        for (Map.Entry<String, String> entry : saved.entrySet()) {
            if (entry.getValue() != null) {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }
}
