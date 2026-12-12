package com.debugagent.inspector;

import com.debugagent.tool.ToolExecutor;
import com.debugagent.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemControlInspectorDumpHeapTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ToolExecutor executor;

    @BeforeEach
    void setUp() {
        ToolRegistry.setAllowMutatingTools(true);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new SystemControlInspector());
        executor = new ToolExecutor(registry);
    }

    @AfterEach
    void tearDown() {
        ToolRegistry.setAllowMutatingTools(false);
    }

    @Test
    void dumpHeapRejectsAbsolutePathOutsideTempDir() throws Exception {
        Path outsideDir = Path.of("target", "dump-heap-escape-test").toAbsolutePath().normalize();
        Files.createDirectories(outsideDir);
        Path outsideFile = outsideDir.resolve("escape-" + System.nanoTime() + ".hprof");
        try {
            String raw = executor.execute("dump_heap",
                    JSON.writeValueAsString(java.util.Map.of("output_path", outsideFile.toString())));
            JsonNode node = JSON.readTree(raw);
            assertTrue(node.has("error"), "expected error for path outside tmpdir, got: " + raw);
            assertTrue(node.get("error").asText().toLowerCase().contains("temporary directory"),
                    "expected temporary directory restriction message, got: " + raw);
            assertFalse(Files.exists(outsideFile), "must not create heap dump outside temporary directory");
        } finally {
            Files.deleteIfExists(outsideFile);
        }
    }

    @Test
    void dumpHeapRejectsTraversalAndSymlinkEscapeOutsideTempDir() throws Exception {
        // Traversal via ..
        Path relativeTarget = Path.of("../escape-" + System.nanoTime() + ".hprof");
        try {
            String traversalRaw = executor.execute("dump_heap",
                    JSON.writeValueAsString(java.util.Map.of("output_path", relativeTarget.toString())));
            JsonNode traversal = JSON.readTree(traversalRaw);
            assertTrue(traversal.has("error"), "expected error for .. traversal: " + traversalRaw);
            assertTrue(traversal.get("error").asText().toLowerCase().contains("temporary directory"),
                    "expected temporary directory restriction message: " + traversalRaw);
        } finally {
            Files.deleteIfExists(relativeTarget.toAbsolutePath().normalize());
        }

        // Symlink inside tmpdir pointing to a directory outside tmpdir
        Path outsideDir = Path.of("target", "dump-heap-symlink-target").toAbsolutePath().normalize();
        Files.createDirectories(outsideDir);
        Path tmpLinkDir = Path.of(System.getProperty("java.io.tmpdir"), "heap-link-" + System.nanoTime());
        Path targetThroughLink = tmpLinkDir.resolve("escaped.hprof");
        Path outsideResolvedFile = outsideDir.resolve("escaped.hprof");
        try {
            Files.createSymbolicLink(tmpLinkDir, outsideDir);
            String symlinkRaw = executor.execute("dump_heap",
                    JSON.writeValueAsString(java.util.Map.of("output_path", targetThroughLink.toString())));
            JsonNode symlink = JSON.readTree(symlinkRaw);
            assertTrue(symlink.has("error"), "expected error for symlink escape: " + symlinkRaw);
            assertTrue(symlink.get("error").asText().toLowerCase().contains("temporary directory"),
                    "expected temporary directory restriction message: " + symlinkRaw);
            assertFalse(Files.exists(outsideResolvedFile), "must not write heap dump through symlink outside tmpdir");
        } finally {
            Files.deleteIfExists(outsideResolvedFile);
            Files.deleteIfExists(tmpLinkDir);
        }
    }

    @Test
    void resolveHeapDumpPathAcceptsPathsInsideTempDirAndRejectsNullByte() throws Exception {
        Path realTmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().toRealPath();

        Path defaultPath = SystemControlInspector.resolveHeapDumpPath(null);
        assertTrue(defaultPath != null && defaultPath.startsWith(realTmp));

        Path relativeInTmp = SystemControlInspector.resolveHeapDumpPath("valid-dump.hprof");
        assertTrue(relativeInTmp != null && relativeInTmp.startsWith(realTmp));

        Path absInTmp = SystemControlInspector.resolveHeapDumpPath(
                Path.of(System.getProperty("java.io.tmpdir"), "nested", "dump.hprof").toString());
        assertTrue(absInTmp != null && absInTmp.startsWith(realTmp));

        assertTrue(SystemControlInspector.resolveHeapDumpPath("bad\0name.hprof") == null);
        assertTrue(SystemControlInspector.resolveHeapDumpPath(System.getProperty("java.io.tmpdir")) == null);
    }
}
