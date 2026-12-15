package com.debugagent.autoconfigure;

import com.debugagent.inspector.ScheduledRunHistory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.scheduling.TaskScheduler;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Wraps every TaskScheduler bean in a recording decorator (M10, get_job_history): the proxy implements
 * the scheduler's own interfaces, so ScheduledAnnotationBeanPostProcessor and lifecycle callbacks see
 * what they expect; each scheduled Runnable is wrapped so its runs land in ScheduledRunHistory.
 */
public class RecordingTaskSchedulerPostProcessor implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof TaskScheduler && !Proxy.isProxyClass(bean.getClass())) {
            ScheduledRunHistory.installed();
            return recordingProxy(bean);
        }
        return bean;
    }

    public static Object recordingProxy(Object scheduler) {
        ClassLoader loader = scheduler.getClass().getClassLoader();
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> type = scheduler.getClass(); type != null; type = type.getSuperclass()) {
            for (Class<?> iface : type.getInterfaces()) {
                interfaces.add(iface);
            }
        }
        List<Class<?>> additional = new ArrayList<>();
        additional.addAll(interfaces);
        // the proxies of equals/hashCode/toString come from Object; nothing else is needed
        return Proxy.newProxyInstance(loader, additional.toArray(new Class<?>[0]), (proxy, method, args) -> {
            String name = method.getName();
            if (method.getParameterCount() == 0 && name.equals("hashCode")) {
                return System.identityHashCode(scheduler);
            }
            if (method.getParameterCount() == 0 && name.equals("toString")) {
                return "recording:" + scheduler;
            }
            if (method.getParameterCount() == 1 && name.equals("equals")) {
                return proxy == args[0];
            }
            if (args != null && args.length > 0 && args[0] instanceof Runnable task
                    && (name.equals("schedule") || name.equals("scheduleAtFixedRate") || name.equals("scheduleWithFixedDelay"))) {
                Object[] wrapped = args.clone();
                wrapped[0] = ScheduledRunHistory.recording(ScheduledRunHistory.jobNameOf(task), task);
                args = wrapped;
            }
            try {
                return method.invoke(scheduler, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }
}
