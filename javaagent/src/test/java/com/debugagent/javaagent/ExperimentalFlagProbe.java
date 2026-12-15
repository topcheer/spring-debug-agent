package com.debugagent.javaagent;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * M10 probe, run by {@link JavaAgentExperimentalFlagM10Test} in a JVM with the shaded JAR as
 * {@code -javaagent}: reads the relocated ByteBuddy's cached {@code EXPERIMENTAL} flag and asks its
 * {@code OpenedClassReader} to read a class file that claims Java 29. The agent's premain runs the property
 * mapping before anything touches ByteBuddy, so the flag shows whether the documented
 * {@code -Dnet.bytebuddy.experimental=true} arrived. Uses reflection only: the relocated names exist in the
 * JAR, not on the compile-time class path.
 */
public final class ExperimentalFlagProbe {

    private ExperimentalFlagProbe() {
    }

    public static void main(String[] args) throws Exception {
        Class<?> reader = Class.forName("com.debugagent.internal.bytebuddy.utility.OpenedClassReader");
        Field experimental = reader.getDeclaredField("EXPERIMENTAL");
        experimental.setAccessible(true);
        System.out.println("PROBE experimental=" + experimental.getBoolean(null));

        byte[] self;
        try (InputStream in = ExperimentalFlagProbe.class.getResourceAsStream("ExperimentalFlagProbe.class")) {
            self = in.readAllBytes();
        }
        byte[] java29 = self.clone();
        java29[6] = 0;
        java29[7] = 73;   // class file major version 73 = Java 29, newer than ByteBuddy 1.18.17 knows (72)
        Method of = reader.getMethod("of", byte[].class);
        try {
            of.invoke(null, (Object) java29);
            System.out.println("PROBE java29=accepted");
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            System.out.println("PROBE java29=rejected: " + cause.getClass().getName() + ": " + cause.getMessage());
        }
        System.out.println("PROBE java=" + System.getProperty("java.version"));
        System.exit(0);   // the agent's HTTP server thread would keep the JVM alive
    }
}
