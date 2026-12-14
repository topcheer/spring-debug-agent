package org.springframework.boot.actuate.health;

import java.util.Map;

/**
 * Test stand-in for Boot's {@code HealthEndpoint}: {@code health()} and {@code healthForPath(String...)}, the
 * two methods the agent's health inspector calls through reflection. The agent has no actuator dependency, so
 * this class exists only in the test tree; it must keep the real type's name. An unknown path answers the
 * UNKNOWN health, as Boot does.
 */
public class HealthEndpoint {

    private final Map<String, Health> contributors;

    public HealthEndpoint(Map<String, Health> contributors) {
        this.contributors = Map.copyOf(contributors);
    }

    public HealthComponent health() {
        Health.Builder builder = Health.up();
        contributors.forEach(builder::withDetail);
        return builder.build();
    }

    public HealthComponent healthForPath(String... path) {
        if (path == null || path.length == 0) {
            return health();
        }
        return contributors.getOrDefault(path[0], Health.unknown().build());
    }
}
