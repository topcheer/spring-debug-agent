package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/** Where this process runs and what it is: the disk, the build, the deployment (M10, pure JDK). */
public class DeploymentInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    /** Set once the first lookup finished; holds that FileStore so the first call has nothing to wait for. */
    private static volatile java.nio.file.FileStore warmedStore;
    private static volatile boolean warmupFinished;

    public DeploymentInspector() {
        // The first getFileStore() of a JVM can take seconds on a loaded machine (macOS statfs on the
        // boot volume measured at 15 s under load 30): warm it in the background so get_disk_usage's
        // first call does not wait for it; until the warm-up ended, the tool says so instead of
        // spending its whole budget (the leader: a first call timed out after 30 s under load 18).
        Thread warmup = new Thread(() -> {
            try {
                warmedStore = Files.getFileStore(Paths.get("").toAbsolutePath());
            } catch (Exception ignored) {
                // the tool reports the real error when asked
            } finally {
                warmupFinished = true;
            }
        }, "debug-agent-disk-usage-warmup");
        warmup.setDaemon(true);
        warmup.start();
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.ctx = applicationContext;
    }

    @DebugTool(description = "Disk space of a path (default: the working directory): total, free, used percent.")
    public Map<String, Object> getDiskUsage(
            @ToolParam(description = "Path to check (default: the working directory).") String path
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path target = path == null || path.isBlank() ? Paths.get("").toAbsolutePath() : Paths.get(path);
        out.put("path", target.toString());
        if (!warmupFinished) {
            // the first lookup of this JVM is still running on another thread: say so, do not wait it out
            out.put("total_bytes", null);
            out.put("free_bytes", null);
            out.put("total_gb", null);
            out.put("free_gb", null);
            out.put("used_pct", null);
            out.put("available", false);
            out.put("reason", "The first disk-usage lookup of this JVM is still running (it can take seconds"
                    + " on a loaded machine); call get_disk_usage again in a moment.");
            out.put("file_store", null);
            out.put("drive_type", null);
            return out;
        }
        try {
            java.nio.file.FileStore store = path == null || path.isBlank() && warmedStore != null
                    ? warmedStore : Files.getFileStore(target);
            long total = store.getTotalSpace();
            long free = store.getUsableSpace();
            out.put("total_bytes", total);
            out.put("free_bytes", free);
            out.put("total_gb", Math.round(total / 1e9 * 100.0) / 100.0);
            out.put("free_gb", Math.round(free / 1e9 * 100.0) / 100.0);
            out.put("used_pct", total == 0 ? null : Math.round((total - free) * 10000.0 / total) / 100.0);
            out.put("available", true);
            out.put("reason", null);
            out.put("file_store", store.name());
            out.put("drive_type", store.type());
        } catch (IOException | RuntimeException e) {
            out.put("total_bytes", null);
            out.put("free_bytes", null);
            out.put("total_gb", null);
            out.put("free_gb", null);
            out.put("used_pct", null);
            out.put("available", false);
            String described = ReflectionHelper.describe(e);
            out.put("reason", described.equals(target.toString()) || described.equals(String.valueOf(target))
                    ? "no such file or directory: " + target : described + " (" + target + ")");
            out.put("file_store", null);
            out.put("drive_type", null);
        }
        return out;
    }

    @DebugTool(description = "What runs here: the Java runtime, this agent's version, the Spring Boot version.")
    public Map<String, Object> getBuildInfo() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runtime_name", ManagementFactory.getRuntimeMXBean().getVmName());
        out.put("runtime_version", ManagementFactory.getRuntimeMXBean().getVmVersion());
        String agentVersion = agentVersion();
        out.put("agent_version", agentVersion);
        out.put("agent_build_time", null);
        out.put("vcs_revision", null);
        out.put("platform", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        out.put("arch", System.getProperty("os.arch"));
        out.put("java_vendor", ManagementFactory.getRuntimeMXBean().getVmVendor());
        out.put("jvm_name", ManagementFactory.getRuntimeMXBean().getName());
        out.put("spring_boot_version", springBootVersion());
        out.put("spring_application_name", ctx == null ? null : ctx.getEnvironment().getProperty("spring.application.name"));
        Object[] buildAndGit = buildAndGit();
        out.put("build_time", buildAndGit[0]);
        out.put("git_commit", buildAndGit[1]);
        return out;
    }

    @DebugTool(description = "Deployment facts: hostname, pid, uptime, container, environment, user, directory.")
    public Map<String, Object> getDeploymentInfo() {
        Map<String, Object> out = new LinkedHashMap<>();
        String hostname;
        try {
            hostname = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            hostname = null;
        }
        out.put("hostname", hostname);
        long pid = ProcessHandle.current().pid();
        out.put("pid", pid);
        out.put("ppid", ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(null));
        out.put("uptime_seconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        String container = containerType();
        out.put("container_detected", container != null);
        out.put("container_type", container);
        out.put("environment", environment());
        out.put("user", System.getProperty("user.name"));
        out.put("working_directory", System.getProperty("user.dir"));
        Environment env = ctx == null ? null : ctx.getEnvironment();
        out.put("active_profiles", env == null ? null : env.getActiveProfiles());
        String port = env == null ? null : env.getProperty("local.server.port");
        out.put("server_port", port == null ? null : parsePort(port));
        out.put("application_name", env == null ? null : env.getProperty("spring.application.name"));
        return out;
    }

    // ---------------------------------------------------------------- helpers

    static String agentVersion() {
        Package pkg = DeploymentInspector.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null) {
            return pkg.getImplementationVersion();
        }
        for (String path : new String[]{"/META-INF/maven/dev.ggcode/spring-debug-agent/pom.properties",
                "/META-INF/maven/com.debugagent/spring-debug-agent/pom.properties"}) {
            try (var in = DeploymentInspector.class.getResourceAsStream(path)) {
                if (in != null) {
                    java.util.Properties properties = new java.util.Properties();
                    properties.load(in);
                    return properties.getProperty("version");
                }
            } catch (IOException ignored) {
                // try the next location
            }
        }
        try (var in = DeploymentInspector.class.getResourceAsStream("/META-INF/maven/com.debugagent/spring-debug-agent/pom.properties")) {
            if (in != null) {
                java.util.Properties properties = new java.util.Properties();
                properties.load(in);
                return properties.getProperty("version");
            }
        } catch (IOException ignored) {
            // fall through: unknown
        }
        return null;
    }

    static String springBootVersion() {
        try {
            Class<?> boot = Class.forName("org.springframework.boot.SpringBootVersion", false,
                    DeploymentInspector.class.getClassLoader());
            return (String) boot.getMethod("getVersion").invoke(null);
        } catch (Exception e) {
            return null;
        }
    }

    private Object[] buildAndGit() {
        Object buildTime = null;
        Object gitCommit = null;
        if (ctx != null) {
            try {
                Class<?> buildProperties = Class.forName("org.springframework.boot.info.BuildProperties", false, ctx.getClassLoader());
                ObjectProvider<?> provider = ctx.getBeanProvider(buildProperties);
                Object build = provider.getIfAvailable();
                if (build != null) {
                    buildTime = ReflectionHelper.invokeMethod(build, "getTime");
                }
            } catch (Exception ignored) {
                // no build-info in this application
            }
            try {
                Class<?> gitProperties = Class.forName("org.springframework.boot.info.GitProperties", false, ctx.getClassLoader());
                ObjectProvider<?> provider = ctx.getBeanProvider(gitProperties);
                Object git = provider.getIfAvailable();
                if (git != null) {
                    gitCommit = ReflectionHelper.invokeMethod(git, "getCommitId");
                }
            } catch (Exception ignored) {
                // no git.properties in this application
            }
        }
        return new Object[]{buildTime, gitCommit};
    }

    private static Object parsePort(String port) {
        try {
            return Integer.parseInt(port.trim());
        } catch (NumberFormatException e) {
            return port;
        }
    }

    static String containerType() {
        try {
            if (Files.exists(Path.of("/.dockerenv"))) {
                return "docker";
            }
            if (Files.exists(Path.of("/run/.containerenv"))) {
                return "podman";
            }
            Path cgroup = Path.of("/proc/self/cgroup");
            if (Files.exists(cgroup)) {
                String content = Files.readString(cgroup);
                if (content.contains("kubepods")) {
                    return "kubernetes";
                }
                if (content.contains("docker") || content.contains("containerd")) {
                    return "docker";
                }
            }
        } catch (Exception ignored) {
            // unreadable: not detected
        }
        return null;
    }

    private String environment() {
        Environment env = ctx == null ? null : ctx.getEnvironment();
        if (env != null) {
            String[] profiles = env.getActiveProfiles();
            if (profiles.length > 0) {
                return String.join(",", profiles);
            }
        }
        String fromEnv = System.getenv("ENVIRONMENT");
        if (fromEnv == null || fromEnv.isBlank()) {
            fromEnv = System.getenv("SPRING_PROFILES_ACTIVE");
        }
        return fromEnv == null || fromEnv.isBlank() ? "unknown" : fromEnv;
    }
}
