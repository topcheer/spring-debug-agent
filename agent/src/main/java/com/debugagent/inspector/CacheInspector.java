package com.debugagent.inspector;

import com.debugagent.tool.annotation.DebugTool;
import com.debugagent.tool.annotation.ToolParam;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Spring Cache statistics inspection tool.
 * Uses reflection on CacheManager and Cache — no hard cache library dependency.
 */
public class CacheInspector implements ApplicationContextAware {

    private ApplicationContext ctx;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.ctx = ctx;
    }

    @DebugTool(description = "Keys of one Spring cache, by prefix: what a cache holds before clearing it.")
    public Map<String, Object> getCacheKeys(
            @ToolParam(description = "Cache name as the cache manager knows it.", required = true) String cache,
            @ToolParam(description = "Only keys starting with this (optional).") String prefix,
            @ToolParam(description = "How many keys to return (1-1000, default 100).") Integer limit
    ) {
        int max = limit == null ? 100 : Math.min(Math.max(limit, 1), 1000);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cache", cache);
        out.put("prefix", prefix == null || prefix.isBlank() ? null : prefix);
        List<Object> keys = new ArrayList<>();
        out.put("count", 0);
        out.put("keys", keys);
        out.put("truncated", false);
        out.put("message", null);
        out.put("available", true);
        out.put("reason", null);
        out.put("error", null);
        try {
            Class<?> managerClass = Class.forName("org.springframework.cache.CacheManager", false, ctx.getClassLoader());
            Map<String, Object> managers = new LinkedHashMap<>(ctx.getBeansOfType((Class<Object>) managerClass));
            if (managers.isEmpty()) {
                out.put("available", false);
                out.put("reason", "No CacheManager bean in this context; @EnableCaching registers one.");
                out.put("cache_type", null);
                return out;
            }
            Object manager = managers.values().iterator().next();
            // through the interface: a package-private manager class would refuse the reflective call
            // a dynamic CacheManager (RedisCacheManager) creates a cache for any name asked: only the
            // names it lists exist, everything else is an error that names them
            Object known = ReflectionHelper.invokeMethod(manager, "getCacheNames");
            Collection<?> knownNames = known instanceof Collection<?> c ? c : List.of();
            if (!knownNames.contains(cache)) {
                out.put("error", "No cache named '" + cache + "'; caches: " + knownNames);
                out.put("message", null);
                out.put("cache_type", null);
                return out;
            }
            Object springCache = managerClass.getMethod("getCache", String.class).invoke(manager, cache == null ? "" : cache);
            Object nativeCache = ReflectionHelper.invokeMethod(springCache, "getNativeCache");
            String type;
            Collection<?> keySet;
            Object asMap = ReflectionHelper.invokeMethod(nativeCache, "asMap");   // Caffeine
            if (asMap instanceof Map<?, ?> map) {
                type = "caffeine";
                keySet = map.keySet();
            } else if (nativeCache instanceof Map<?, ?> map) {
                type = nativeCache.getClass().getName().contains("Concurrent") ? "concurrentMap" : "other";
                keySet = map.keySet();
            } else {
                String nativeName = nativeCache == null ? "" : nativeCache.getClass().getName();
                type = nativeName.contains("Redis") ? "redis" : "other";
                out.put("available", false);
                out.put("reason", "A " + type + " cache cannot list its keys here" + ("redis".equals(type)
                        ? " (it would need a SCAN; get_redis(view=key) reads one key)" : "") + ".");
                out.put("cache_type", type);
                return out;
            }
            out.put("cache_type", type);
            for (Object key : keySet) {
                if (prefix != null && !prefix.isBlank() && !String.valueOf(key).startsWith(prefix)) {
                    continue;
                }
                if (keys.size() >= max) {
                    out.put("truncated", true);
                    break;
                }
                keys.add(key);
            }
            out.put("count", keys.size());
            out.put("message", keys.isEmpty() ? "No key" + (prefix == null || prefix.isBlank() ? "" : " starting with '" + prefix + "'")
                    + " in cache '" + cache + "'." : null);
        } catch (Exception e) {
            out.put("error", ReflectionHelper.describe(e));
        }
        return out;
    }

    @DebugTool(description = "Spring Cache statistics: cache names, sizes, and hit/miss ratios.")
    public List<Map<String, Object>> getCacheStats() {
        List<Map<String, Object>> results = new ArrayList<>();

        try {
            Object cacheManager = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.cache.CacheManager");
            if (cacheManager == null) {
                results.add(Map.of("info", "No CacheManager found. @EnableCaching may not be enabled."));
                return results;
            }

            // Get cache names
            Object cacheNames = ReflectionHelper.invokeMethod(cacheManager, "getCacheNames");
            if (!(cacheNames instanceof Collection<?> names)) {
                results.add(Map.of("error", "Could not retrieve cache names"));
                return results;
            }

            for (Object name : names) {
                Map<String, Object> cacheInfo = new LinkedHashMap<>();
                cacheInfo.put("name", name.toString());

                Object cache = null;
                try {
                    Method getCache = cacheManager.getClass().getMethod("getCache", String.class);
                    cache = getCache.invoke(cacheManager, name.toString());
                } catch (Exception ignored) {}

                if (cache != null) {
                    cacheInfo.put("type", cache.getClass().getSimpleName());

                    // Try getNativeCache() to access underlying cache
                    Object nativeCache = ReflectionHelper.invokeMethod(cache, "getNativeCache");
                    if (nativeCache != null) {
                        Map<String, Object> nativeStats = inspectNativeCache(nativeCache);
                        if (!nativeStats.isEmpty()) {
                            cacheInfo.put("stats", nativeStats);
                        }
                    }

                    // Try size estimation
                    if (nativeCache instanceof Map<?, ?> map) {
                        cacheInfo.put("size", map.size());
                    } else {
                        Object size = estimateCacheSize(nativeCache);
                        if (size != null) cacheInfo.put("size", size);
                    }
                }

                results.add(cacheInfo);
            }

            if (results.isEmpty()) {
                results.add(Map.of("info", "No caches registered"));
            }
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to get cache stats: " + e.getMessage()));
        }

        return results;
    }

    private Map<String, Object> inspectNativeCache(Object nativeCache) {
        Map<String, Object> stats = new LinkedHashMap<>();

        // Try Caffeine cache stats
        try {
            Object estimatedSize = ReflectionHelper.invokeMethod(nativeCache, "estimatedSize");
            if (estimatedSize != null) stats.put("estimatedSize", estimatedSize);

            Object statsObj = ReflectionHelper.invokeMethod(nativeCache, "stats");
            if (statsObj != null) {
                Object hitCount = ReflectionHelper.invokeMethod(statsObj, "hitCount");
                Object missCount = ReflectionHelper.invokeMethod(statsObj, "missCount");
                Object evictionCount = ReflectionHelper.invokeMethod(statsObj, "evictionCount");
                Object requestCount = ReflectionHelper.invokeMethod(statsObj, "requestCount");
                if (hitCount != null) stats.put("hitCount", hitCount);
                if (missCount != null) stats.put("missCount", missCount);
                if (evictionCount != null) stats.put("evictionCount", evictionCount);
                if (requestCount != null) {
                    stats.put("requestCount", requestCount);
                    long hits = hitCount instanceof Number ? ((Number) hitCount).longValue() : 0;
                    long total = requestCount instanceof Number ? ((Number) requestCount).longValue() : 0;
                    if (total > 0) {
                        stats.put("hitRate", String.format("%.2f%%", (double) hits / total * 100));
                    }
                }
            }
        } catch (Exception ignored) {}

        return stats;
    }

    private Object estimateCacheSize(Object nativeCache) {
        if (nativeCache instanceof Map<?, ?> map) return map.size();
        // Try size() method via reflection for JCache or other implementations
        Object size = ReflectionHelper.invokeMethod(nativeCache, "size");
        return size;
    }

    @DebugTool(mutating = true, description = "Evict all entries from a cache, or clear a specific key.")
    public Map<String, Object> evictCache(
            @ToolParam(description = "Cache name to evict.") String cacheName,
            @ToolParam(description = "Specific key to evict (null to clear entire cache).", required = false) String key
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        try {
            Object cacheManager = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.cache.CacheManager");
            if (cacheManager == null) {
                result.put("error", "No CacheManager found");
                return result;
            }

            Object cache = ReflectionHelper.invokeMethod(cacheManager, "getCache", cacheName);
            if (cache == null) {
                result.put("error", "Cache not found: " + cacheName);
                return result;
            }

            if (key != null && !key.isEmpty()) {
                ReflectionHelper.invokeMethod(cache, "evict", key);
                result.put("status", "evicted_key");
                result.put("cacheName", cacheName);
                result.put("key", key);
            } else {
                ReflectionHelper.invokeMethod(cache, "clear");
                result.put("status", "cleared");
                result.put("cacheName", cacheName);
            }
        } catch (Exception e) {
            result.put("error", "Failed to evict cache: " + e.getMessage());
        }

        return result;
    }

    @DebugTool(description = "Cache configuration: Caffeine spec, TTL, max size, weigher, expireAfterWrite, expireAfterAccess, recordStats settings.")
    public List<Map<String, Object>> getCacheConfig() {
        List<Map<String, Object>> results = new ArrayList<>();

        try {
            Object cacheManager = ReflectionHelper.getFirstBeanOfType(ctx,
                    "org.springframework.cache.CacheManager");
            if (cacheManager == null) {
                results.add(Map.of("info", "No CacheManager found"));
                return results;
            }

            Map<String, Object> cmInfo = new LinkedHashMap<>();
            cmInfo.put("cacheManagerType", cacheManager.getClass().getName());

            Object cacheNames = ReflectionHelper.invokeMethod(cacheManager, "getCacheNames");
            if (cacheNames instanceof Collection<?> names) {
                for (Object name : names) {
                    Map<String, Object> cfg = new LinkedHashMap<>();
                    cfg.put("cacheName", name.toString());

                    Object cache = ReflectionHelper.invokeMethod(cacheManager, "getCache", name.toString());
                    if (cache != null) {
                        Object nativeCache = ReflectionHelper.invokeMethod(cache, "getNativeCache");
                        cfg.put("nativeType", nativeCache != null ? nativeCache.getClass().getName() : "unknown");

                        // Caffeine: try to read builder spec
                        if (nativeCache != null && nativeCache.getClass().getName().contains("Caffeine")) {
                            Map<String, Object> caffeine = new LinkedHashMap<>();
                            try {
                                Object policy = ReflectionHelper.invokeMethod(nativeCache, "policy");
                                if (policy != null) {
                                    caffeine.put("policy", policy.getClass().getSimpleName());

                                    // Try expireAfterWrite
                                    Object expireVar = ReflectionHelper.invokeMethod(policy, "expireAfterWrite");
                                    if (expireVar != null) {
                                        caffeine.put("expireAfterWrite", ReflectionHelper.safeToString(expireVar));
                                    }
                                    Object expireAcc = ReflectionHelper.invokeMethod(policy, "expireAfterAccess");
                                    if (expireAcc != null) {
                                        caffeine.put("expireAfterAccess", ReflectionHelper.safeToString(expireAcc));
                                    }
                                }
                            } catch (Exception ignored) {}
                            cfg.put("caffeineConfig", caffeine);
                        }
                    }

                    results.add(cfg);
                }
            }
            results.add(0, cmInfo);
        } catch (Exception e) {
            results.add(Map.of("error", "Failed to get cache config: " + e.getMessage()));
        }

        return results;
    }
}
