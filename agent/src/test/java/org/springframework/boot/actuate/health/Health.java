package org.springframework.boot.actuate.health;

import java.util.LinkedHashMap;
import java.util.Map;

/** Test stand-in for Boot's {@code Health}: a builder with {@code up()}, {@code down()}, {@code unknown()}. Test tree only. */
public final class Health extends HealthComponent {

    private Health(Status status, Map<String, Object> details) {
        super(status, details);
    }

    public static Builder up() {
        return new Builder(Status.UP);
    }

    public static Builder down() {
        return new Builder(Status.DOWN);
    }

    public static Builder status(String text) {
        return new Builder(new Status(text));
    }

    public static Builder unknown() {
        return new Builder(Status.UNKNOWN);
    }

    public static final class Builder {

        private final Status status;
        private final Map<String, Object> details = new LinkedHashMap<>();

        Builder(Status status) {
            this.status = status;
        }

        public Builder withDetail(String name, Object value) {
            details.put(name, value);
            return this;
        }

        public Health build() {
            return new Health(status, details);
        }
    }
}
