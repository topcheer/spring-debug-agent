package com.debugagent.autoconfigure;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Loads the embedded agent when it is enabled <em>or</em> when the runtime switch is opted into:
 * {@code debug-agent.enabled=false} alone stays a hard-off (nothing is created), but together with
 * {@code debug-agent.runtime-toggle=true} the components exist behind a closed gate that answers
 * 404 and takes no sample. A plain {@code @ConditionalOnProperty} cannot express that "or".
 *
 * <p>Both flags resolve the way {@link DebugAgentProperties} does: the property if set, otherwise
 * the documented environment variable, otherwise the default. A set property keeps the rule of the
 * former {@code @ConditionalOnProperty(havingValue = "true")}: only {@code true} (any case) is on,
 * anything else is off.
 */
class EnabledOrRuntimeToggleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment environment = context.getEnvironment();
        return flag(environment, "debug-agent.enabled", DebugAgentProperties.ENV_ENABLED, true)
                || flag(environment, "debug-agent.runtime-toggle", DebugAgentProperties.ENV_RUNTIME_TOGGLE, false);
    }

    /** The property if it is set (Spring's env var names resolve through it), else the environment variable, else the default. */
    static boolean flag(Environment environment, String property, String envVar, boolean defaultValue) {
        String configured = environment.getProperty(property);
        return configured != null ? "true".equalsIgnoreCase(configured.trim())
                : DebugAgentProperties.resolveBoolEnv(envVar, defaultValue);
    }
}
