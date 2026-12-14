package org.springframework.boot.actuate.health;

import java.util.Map;

/** Test stand-in for Boot's {@code HealthComponent}: a status and details. Test tree only; same name as the real type. */
public abstract class HealthComponent {

    private final Status status;
    private final Map<String, Object> details;

    protected HealthComponent(Status status, Map<String, Object> details) {
        this.status = status;
        this.details = details;
    }

    public Status getStatus() {
        return status;
    }

    public Map<String, Object> getDetails() {
        return details;
    }
}
