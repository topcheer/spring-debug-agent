package org.springframework.boot.actuate.health;

import java.util.Map;

/**
 * Test stand-in for Boot's {@code HealthContributorRegistry}: only what the agent's health inspector reads
 * through reflection ({@code getNames()}). The agent has no actuator dependency, so this class exists only
 * in the test tree; it must keep the real type's name.
 */
public interface HealthContributorRegistry {

    java.util.stream.Stream<String> getNames();

    /** A registry of the given contributors, as Boot's {@code DefaultHealthContributorRegistry} would hold them. */
    static HealthContributorRegistry of(Map<String, Health> contributors) {
        return () -> contributors.keySet().stream();
    }
}
