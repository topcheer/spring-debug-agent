package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisInspectorConnectionCloseTest {

    private static RedisConnectionFactory mockFactory(AtomicInteger openCount, AtomicInteger closeCount, boolean failCommands) {
        return (RedisConnectionFactory) Proxy.newProxyInstance(
                RedisConnectionFactory.class.getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        openCount.incrementAndGet();
                        return mockConnection(closeCount, failCommands);
                    }
                    return null;
                });
    }

    public interface SlowLogRedisConnection extends RedisConnection {
        List<?> slowLogGet(long count);
    }

    private static RedisConnection mockConnection(AtomicInteger closeCount, boolean failCommands) {
        return (RedisConnection) Proxy.newProxyInstance(
                SlowLogRedisConnection.class.getClassLoader(),
                new Class<?>[]{SlowLogRedisConnection.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("close".equals(name)) {
                        closeCount.incrementAndGet();
                        return null;
                    }
                    if (failCommands) {
                        throw new RuntimeException("redis command failed: " + name);
                    }
                    return switch (name) {
                        case "info" -> {
                            Properties p = new Properties();
                            p.setProperty("redis_version", "7.2.0");
                            yield p;
                        }
                        case "dbSize" -> 42L;
                        case "slowLogGet" -> List.of();
                        case "type" -> DataType.STRING;
                        case "ttl" -> 60L;
                        case "get" -> "hello".getBytes(StandardCharsets.UTF_8);
                        default -> null;
                    };
                });
    }

    @Test
    void redisToolsCloseConnectionAfterSuccess() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();

        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean(RedisConnectionFactory.class, () -> mockFactory(opened, closed, false));
            ctx.refresh();

            RedisInspector inspector = new RedisInspector();
            inspector.setApplicationContext(ctx);
            ToolRegistry registry = new ToolRegistry();
            registry.register(inspector);
            ToolExecutor executor = new ToolExecutor(registry);

            String info = executor.execute("get_redis_info", "{}");
            assertTrue(info.contains("7.2.0"), info);

            String slowlog = executor.execute("get_redis_slowlog", "{\"count\":5}");
            assertEquals("[]", slowlog);

            String keyInfo = executor.execute("get_redis_key_info", "{\"key\":\"session:1\"}");
            assertTrue(keyInfo.contains("hello"), keyInfo);

            assertEquals(3, opened.get());
            assertEquals(3, closed.get(), "every RedisConnection opened by RedisInspector must be closed");
        }
    }

    @Test
    void redisToolsCloseConnectionWhenCommandThrows() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();

        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean(RedisConnectionFactory.class, () -> mockFactory(opened, closed, true));
            ctx.refresh();

            RedisInspector inspector = new RedisInspector();
            inspector.setApplicationContext(ctx);
            ToolRegistry registry = new ToolRegistry();
            registry.register(inspector);
            ToolExecutor executor = new ToolExecutor(registry);

            String info = executor.execute("get_redis_info", "{}");
            assertTrue(info.contains("error"), info);

            String slowlog = executor.execute("get_redis_slowlog", "{\"count\":5}");
            assertTrue(slowlog.contains("error"), slowlog);

            String keyInfo = executor.execute("get_redis_key_info", "{\"key\":\"session:1\"}");
            assertTrue(keyInfo.contains("error"), keyInfo);

            assertEquals(3, opened.get());
            assertEquals(3, closed.get(), "RedisConnection must be closed even when a command throws");
        }
    }
}
