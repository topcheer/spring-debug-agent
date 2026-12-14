package org.springframework.boot.actuate.health;

import java.util.Map;

/** Test stand-in for Boot's {@code Status}: {@code UP}, {@code DOWN}, {@code UNKNOWN} and free text. Test tree only. */
public final class Status {

    public static final Status UP = new Status("UP");
    public static final Status DOWN = new Status("DOWN");
    public static final Status OUT_OF_SERVICE = new Status("OUT_OF_SERVICE");
    public static final Status UNKNOWN = new Status("UNKNOWN");

    private static final Map<String, Status> KNOWN = Map.of(
            "UP", UP, "DOWN", DOWN, "OUT_OF_SERVICE", OUT_OF_SERVICE, "UNKNOWN", UNKNOWN);

    private final String code;

    public Status(String code) {
        this.code = code;
    }

    public String getCode() {
        return code;
    }

    @Override
    public String toString() {
        return code;
    }
}
