package com.debugagent;

/**
 * The user-facing switch for ByteBuddy's experimental mode and the words that go with it.
 *
 * <p>Deliberately outside the packages the javaagent build relocates (like {@link RuntimeSwitch} and the
 * metrics recorder), so in the fat JAR this class keeps its name and the documented flag name in its
 * constants; the launcher side ({@code com.debugagent.javaagent.JavaAgentBootstrap}) maps that documented
 * name to the agent's private copy of ByteBuddy at premain. Code in the relocated packages asks this class
 * instead of naming the original package itself: the relocation pin test forbids any such constant under
 * {@code com/debugagent/internal/}, and a relocated constant would name a property the user cannot set.
 *
 * <p>The bundled ByteBuddy 1.18.17 reads class files up to Java {@value #MAX_JAVA}; on a newer JVM a class
 * loaded after a watch point is set needs the flag (or a newer ByteBuddy), while the redefinition of
 * already-loaded classes works without it.
 *
 * <p>The flag name is put together from parts on purpose. Written as one string literal it is a compile-time
 * constant, and the shade plugin relocates every {@code net.bytebuddy.} constant it finds - in 0.18.0 and
 * 0.18.1 that turned this constant into the relocated name inside the fat JAR, so the documented flag was
 * never read in javaagent mode. With the parts neither matches the relocation pattern.
 */
public final class ByteBuddyMode {

    /** Class file version the bundled ByteBuddy reads without the experimental flag (ByteBuddy 1.18.17). */
    public static final int MAX_JAVA = 28;

    /** The documented flag, {@code -Dnet.bytebuddy.experimental=true}, assembled so that the shade plugin leaves it alone. */
    public static final String EXPERIMENTAL_FLAG = String.join("", "net.", "bytebuddy.", "experimental");

    private ByteBuddyMode() {
    }

    /** Whether the JVM was started with the documented flag (read here, where the name is not relocated). */
    public static boolean requested() {
        return Boolean.getBoolean(EXPERIMENTAL_FLAG);
    }

    /**
     * The warning for a JVM newer than the bundled ByteBuddy supports, or null on a supported one or with
     * the flag: the watch point takes effect on the classes that are loaded already; a class loaded after
     * it is set needs the flag or a newer ByteBuddy.
     */
    public static String warning(int javaVersion) {
        if (javaVersion <= MAX_JAVA || requested()) {
            return null;
        }
        return "This JVM is Java " + javaVersion + "; the bundled ByteBuddy 1.18.17 supports class files up to Java "
                + MAX_JAVA + ". The watch point takes effect on the classes that are loaded already;"
                + " a class loaded after it is set needs -D" + EXPERIMENTAL_FLAG + "=true (or a newer ByteBuddy).";
    }

    /** {@link #warning} for this JVM. */
    public static String warningForThisJvm() {
        int version;
        try {
            version = Integer.parseInt(System.getProperty("java.specification.version", "17"));
        } catch (NumberFormatException e) {
            return null;
        }
        return warning(version);
    }
}
