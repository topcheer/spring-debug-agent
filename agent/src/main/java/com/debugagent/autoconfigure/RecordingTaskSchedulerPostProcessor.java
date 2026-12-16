package com.debugagent.autoconfigure;

import com.debugagent.inspector.ScheduledRunHistory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.scheduling.TaskScheduler;
import org.aopalliance.intercept.MethodInterceptor;

/**
 * Wraps every TaskScheduler bean in a recording decorator (M10, get_job_history): a CGLIB subclass proxy of
 * the scheduler's own class, so an application that injects the scheduler by its concrete type
 * (ThreadPoolTaskScheduler) still gets one, and ScheduledAnnotationBeanPostProcessor and the lifecycle
 * callbacks see the class they expect; each scheduled Runnable is wrapped so its runs land in
 * ScheduledRunHistory. Without spring-aop on the classpath nothing is decorated, and get_job_history
 * says so.
 */
public class RecordingTaskSchedulerPostProcessor implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof TaskScheduler) || AopUtils.isAopProxy(bean)) {
            return bean;
        }
        try {
            ScheduledRunHistory.installed();
            return recordingProxy(bean);
        } catch (Exception e) {
            // a scheduler class CGLIB cannot subclass (final, no visible constructor): left as it is
            ScheduledRunHistory.notInstalled();
            return bean;
        }
    }

    public static Object recordingProxy(Object scheduler) {
        ProxyFactory factory = new ProxyFactory(scheduler);
        factory.setProxyTargetClass(true);
        factory.addAdvice((MethodInterceptor) invocation -> {
            Object[] args = invocation.getArguments();
            String name = invocation.getMethod().getName();
            if (args.length > 0 && args[0] instanceof Runnable task
                    && (name.equals("schedule") || name.equals("scheduleAtFixedRate") || name.equals("scheduleWithFixedDelay"))) {
                Object[] wrapped = args.clone();
                wrapped[0] = ScheduledRunHistory.recording(ScheduledRunHistory.jobNameOf(task), task);
                return AopUtils.invokeJoinpointUsingReflection(invocation.getThis(), invocation.getMethod(), wrapped);
            }
            return invocation.proceed();
        });
        return factory.getProxy();
    }
}
