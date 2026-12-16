package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Scheduled tasks and async thread pool inspection tools.
 * Uses reflection on Spring's ScheduledTaskHolder and ThreadPoolTaskExecutor.
 */
public class TaskInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    // ==================== Scheduled Tasks ====================

    @DebugTool(description = "Recent runs of the @Scheduled tasks: when each ran, how long, whether it succeeded.")
    public Map<String, Object> getJobHistory(
            @ToolParam(description = "Only this job (Class.method); omitted: every job.") String jobName,
            @ToolParam(description = "Entries per job (1-500; 50 for one job, 5 for every job).") Integer limit
    ) {
        // every job asked: 5 entries each, or the answer does not fit the result budget (the leader's check);
        // one job asked: 50
        int max = limit == null ? (jobName == null || jobName.isBlank() ? 5 : 50) : Math.min(Math.max(limit, 1), 500);
        List<String> registered = registeredJobs();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("job_count", 0);
        out.put("jobs", new ArrayList<>());
        // the contract: available is the array of the registered job names (never a boolean here)
        out.put("available", registered);
        out.put("registered", registered);   // the same names, spelled out for readers of the answer
        out.put("source", "scheduled");   // @Scheduled runs; Quartz and Batch history have their own tools
        out.put("error", null);
        out.put("reason", null);
        if (!ScheduledRunHistory.isInstalled()) {
            out.put("reason", "This agent got the context after SpringApplication.run (javaagent mode), so the"
                    + " application's TaskScheduler was already in use and @Scheduled runs are not recorded.");
            out.put("scheduler", schedulerBeans());
            if (jobName != null && !jobName.isBlank()) {
                out.put("error", "No @Scheduled job named '" + jobName + "' has recorded runs" + (registered.contains(jobName) ? "" : " and it is not registered") + "; registered: " + registered + ".");
            }
            out.put("message", "No @Scheduled run is recorded in javaagent mode" + (jobName == null || jobName.isBlank() ? "" : " for '" + jobName + "'")
                    + "; the registered tasks are listed by get_scheduling(view=tasks), Quartz and Batch history by"
                    + " get_quartz(view=history) and get_batch(view=executions)."
                    + (registered.isEmpty() ? "" : " Registered: " + registered) + ".");
            return out;
        }
        java.util.Map<String, List<ScheduledRunHistory.Run>> runs = ScheduledRunHistory.snapshot();
        List<Map<String, Object>> jobs = new ArrayList<>();
        for (Map.Entry<String, List<ScheduledRunHistory.Run>> entry : runs.entrySet()) {
            if (jobName != null && !jobName.isBlank() && !jobName.equals(entry.getKey())) {
                continue;
            }
            List<ScheduledRunHistory.Run> all = entry.getValue();
            Map<String, Object> job = new LinkedHashMap<>();
            job.put("job_name", entry.getKey());
            long successful = all.stream().filter(r -> "success".equals(r.status())).count();
            long failed = all.stream().filter(r -> "failed".equals(r.status())).count();
            job.put("total_runs", all.size());
            job.put("successful", successful);
            job.put("failed", failed);
            job.put("avg_duration_ms", all.isEmpty() ? null : Math.round(all.stream().mapToLong(ScheduledRunHistory.Run::durationMs).average().orElse(0) * 10.0) / 10.0);
            ScheduledRunHistory.Run last = all.isEmpty() ? null : all.get(0);
            job.put("last_run", last == null ? null : last.startedAt().toString());
            job.put("last_status", last == null ? null : last.status());
            job.put("last_error", last == null ? null : last.error());
            job.put("entry_count", all.size());
            List<Map<String, Object>> history = new ArrayList<>();
            for (ScheduledRunHistory.Run run : all.subList(0, Math.min(max, all.size()))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("started_at", run.startedAt().toString());
                item.put("duration_ms", run.durationMs());
                item.put("status", run.status());
                item.put("error", run.error());
                item.put("time", run.startedAt().toString());
                history.add(item);
            }
            job.put("history", history);
            jobs.add(job);
        }
        if (jobName != null && !jobName.isBlank() && jobs.isEmpty()) {
            out.put("error", "No @Scheduled job named '" + jobName + "'; registered: " + registered + ".");
            out.put("message", null);   // the error says it; a message would repeat it
        } else {
            out.put("message", jobs.isEmpty() ? "No @Scheduled run recorded yet"
                    + (registered.isEmpty() ? " (and no @Scheduled task is registered)." : " (registered: " + registered + "); the first run of each task records one.") : null);
        }
        out.put("job_count", jobs.size());
        out.put("jobs", jobs);
        out.put("scheduler", schedulerBeans());   // the TaskScheduler bean names (each under the recording decorator)
        fitBudget(out, jobs, max, jobName != null && !jobName.isBlank());
        return out;
    }

    /** The answer must not be left to the generic "result too large" (12,000 characters): fewer history entries, shorter errors, fewer jobs. */
    static final int ANSWER_BUDGET_CHARS = 12_000;

    private static void fitBudget(Map<String, Object> out, List<Map<String, Object>> jobs, int asked, boolean oneJob) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            // alphabetical, like the tool truncation: the prefix shown is deterministic
            jobs.sort(java.util.Comparator.comparing(job -> String.valueOf(job.get("job_name"))));
            int keep = asked;
            while (size(mapper, out) > ANSWER_BUDGET_CHARS && keep > 0) {
                keep = keep / 2 == 0 ? 0 : keep / 2;
                for (Map<String, Object> job : jobs) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> history = (List<Map<String, Object>>) job.get("history");
                    if (history.size() > keep) {
                        job.put("history", new ArrayList<>(history.subList(0, keep)));
                    }
                    job.put("history_truncated", ((Number) job.get("entry_count")).intValue() > keep);
                }
            }
            String how = keep < asked ? keep + " history entries per job (entry_count is the real number)" : null;
            // many jobs with long errors: the summaries alone can be over the budget
            if (size(mapper, out) > ANSWER_BUDGET_CHARS) {
                for (Map<String, Object> job : jobs) {
                    Object lastError = job.get("last_error");
                    if (lastError instanceof String text && text.length() > 120) {
                        job.put("last_error", text.substring(0, 120) + "...");
                    }
                }
            }
            int total = jobs.size();
            while (size(mapper, out) > ANSWER_BUDGET_CHARS && jobs.size() > 1) {
                jobs.remove(jobs.size() - 1);
            }
            out.put("job_count", total);
            if (jobs.size() < total) {
                out.put("jobs_shown", jobs.size());
                how = (how == null ? "" : how + "; ") + jobs.size() + " of " + total + " jobs shown (alphabetical order)";
            }
            if (how != null) {
                out.put("message", "Trimmed to fit " + ANSWER_BUDGET_CHARS + " characters: " + how
                        + (oneJob ? "." : "; ask for one job_name for more."));
            }
        } catch (Exception ignored) {
            // sizing is best effort; the generic trimming still exists behind it
        }
    }

    /** 500 characters of margin: the executor measures the serialized, redacted tree, which differs slightly. */
    private static int size(com.fasterxml.jackson.databind.ObjectMapper mapper, Map<String, Object> out) throws com.fasterxml.jackson.core.JsonProcessingException {
        return mapper.writeValueAsString(out).length() + 500;
    }

    private String schedulerBeans() {
        try {
            Class<?> schedulerClass = Class.forName("org.springframework.scheduling.TaskScheduler", false, ctx.getClassLoader());
            return String.join(",", ctx.getBeansOfType(schedulerClass).keySet());
        } catch (Exception e) {
            return "";
        }
    }

    private List<String> registeredJobs() {
        List<String> names = new ArrayList<>();
        try {
            // the processor that registers @Scheduled tasks (the same lookup as get_scheduling(view=tasks));
            // ScheduledTask.getTask() gives the Task, its getRunnable() the runnable Spring scheduled
            for (Object holder : ReflectionHelper.getBeansOfType(ctx,
                    "org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor")) {
                Object tasks = ReflectionHelper.invokeMethod(holder, "getScheduledTasks");
                if (!(tasks instanceof java.util.Collection<?> collection)) {
                    continue;
                }
                for (Object scheduledTask : collection) {
                    Object task = ReflectionHelper.invokeMethod(scheduledTask, "getTask");
                    Object runnable = task == null ? null : ReflectionHelper.invokeMethod(task, "getRunnable");
                    if (runnable instanceof Runnable r) {
                        names.add(ScheduledRunHistory.jobNameOf(r));
                    }
                }
            }
        } catch (Exception ignored) {
            // no @EnableScheduling: nothing registered
        }
        return names;
    }

    @DebugTool(description = "@Scheduled tasks in the application: method name, cron expression, fixed rate, initial delay, and next scheduled run time.")
    public List<Map<String, Object>> getScheduledTasks() {
        List<Map<String, Object>> results = new ArrayList<>();

        try {
            // ScheduledTaskHolder is implemented by ScheduledAnnotationBeanPostProcessor
            List<Object> holders = ReflectionHelper.getBeansOfType(ctx,
                    "org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor");

            if (holders.isEmpty()) {
                results.add(Map.of("info", "No @Scheduled task processor found. @EnableScheduling may not be enabled."));
                return results;
            }

            for (Object holder : holders) {
                // getScheduledTasks() returns Set<ScheduledTask>
                Object tasks = ReflectionHelper.invokeMethod(holder, "getScheduledTasks");
                if (tasks instanceof Set<?> taskSet) {
                    for (Object task : taskSet) {
                        Map<String, Object> info = extractScheduledTaskInfo(task);
                        if (info != null) results.add(info);
                    }
                }
            }

            if (results.isEmpty()) {
                results.add(Map.of("info", "No @Scheduled tasks registered"));
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to list scheduled tasks: " + e.getMessage()));
        }

        return results;
    }

    private Map<String, Object> extractScheduledTaskInfo(Object scheduledTask) {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            // ScheduledTask.getTask() returns Task (Runnable)
            Object task = ReflectionHelper.invokeMethod(scheduledTask, "getTask");
            if (task == null) return null;

            // Get the Runnable — could be ScheduledMethodRunnable
            Object runnable = ReflectionHelper.invokeMethod(task, "getRunnable");
            if (runnable == null) return null;

            // ScheduledMethodRunnable has getMethod() and getTarget()
            Method getMethod = ReflectionHelper.findMethod(runnable.getClass(), "getMethod");
            Method getTarget = ReflectionHelper.findMethod(runnable.getClass(), "getTarget");

            if (getMethod != null) {
                getMethod.setAccessible(true);
                Method method = (Method) getMethod.invoke(runnable);
                info.put("method", method.getName());
                info.put("class", method.getDeclaringClass().getSimpleName());
            }

            // Try to get future for next execution time
            Object future = ReflectionHelper.invokeMethod(scheduledTask, "getFuture");
            if (future != null) {
                info.put("schedulerType", future.getClass().getSimpleName());
                // Try scheduledExecutionTime on ScheduledFuture
                try {
                    Method nextTime = ReflectionHelper.findMethod(future.getClass(), "getDelay", java.util.concurrent.TimeUnit.class);
                    if (nextTime != null) {
                        nextTime.setAccessible(true);
                        long delayMs = (long) nextTime.invoke(future, java.util.concurrent.TimeUnit.MILLISECONDS);
                        info.put("nextRunInMs", delayMs);
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            return null;
        }
        return info.isEmpty() ? null : info;
    }

    // ==================== Async Thread Pools ====================

    @DebugTool(description = "Async thread pool statistics: active threads, queue size, completed task count, max pool size.")
    public List<Map<String, Object>> getAsyncTaskInfo() {
        List<Map<String, Object>> results = new ArrayList<>();

        try {
            // Find all ThreadPoolTaskExecutor beans
            List<Object> executors = ReflectionHelper.getBeansOfType(ctx,
                    "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor");

            for (Object exec : executors) {
                Map<String, Object> info = new LinkedHashMap<>();
                // Try to get the underlying ThreadPoolExecutor
                Object pool = ReflectionHelper.invokeMethod(exec, "getThreadPoolExecutor");
                if (pool != null) {
                    info.put("type", "ThreadPoolTaskExecutor");
                    info.put("activeCount", ReflectionHelper.invokeMethod(pool, "getActiveCount"));
                    info.put("poolSize", ReflectionHelper.invokeMethod(pool, "getPoolSize"));
                    info.put("maxPoolSize", ReflectionHelper.invokeMethod(pool, "getMaximumPoolSize"));
                    info.put("corePoolSize", ReflectionHelper.invokeMethod(pool, "getCorePoolSize"));
                    info.put("queueSize", ReflectionHelper.invokeMethod(pool, "getQueue") != null
                            ? ReflectionHelper.invokeMethod(ReflectionHelper.invokeMethod(pool, "getQueue"), "size")
                            : "unknown");
                    info.put("completedTaskCount", ReflectionHelper.invokeMethod(pool, "getCompletedTaskCount"));
                    info.put("taskCount", ReflectionHelper.invokeMethod(pool, "getTaskCount"));
                    results.add(info);
                }
            }

            // Also check raw ExecutorService beans
            List<Object> rawExecutors = ReflectionHelper.getBeansOfType(ctx,
                    "java.util.concurrent.ThreadPoolExecutor");
            for (Object exec : rawExecutors) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("type", "ThreadPoolExecutor");
                info.put("beanClass", exec.getClass().getSimpleName());
                info.put("activeCount", ReflectionHelper.invokeMethod(exec, "getActiveCount"));
                info.put("poolSize", ReflectionHelper.invokeMethod(exec, "getPoolSize"));
                info.put("maxPoolSize", ReflectionHelper.invokeMethod(exec, "getMaximumPoolSize"));
                info.put("queueSize", ReflectionHelper.invokeMethod(
                        ReflectionHelper.invokeMethod(exec, "getQueue"), "size"));
                info.put("completedTaskCount", ReflectionHelper.invokeMethod(exec, "getCompletedTaskCount"));
                results.add(info);
            }

            if (results.isEmpty()) {
                results.add(Map.of("info", "No thread pool executors found"));
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to get async info: " + e.getMessage()));
        }

        return results;
    }
}
