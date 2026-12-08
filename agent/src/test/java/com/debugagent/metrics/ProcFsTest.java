package com.debugagent.metrics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The procfs readings of the default collector against fixtures: statm is parsed in pages, the
 * fd/task counts are directory entry counts, and nothing is read off Linux (or from a missing
 * file) - those values are {@code null}, never a process spawn.
 */
class ProcFsTest {

    @TempDir
    Path root;

    private String savedRoot;
    private boolean savedLinux;
    private boolean savedDarwin;
    private String savedDevFd;

    @AfterEach
    void restore() {
        ProcFs.procRoot = savedRoot;
        ProcFs.linux = savedLinux;
        ProcFs.darwin = savedDarwin;
        ProcFs.devFd = savedDevFd;
    }

    private void procfsFixture() throws IOException {
        savedRoot = ProcFs.procRoot;
        savedLinux = ProcFs.linux;
        savedDarwin = ProcFs.darwin;
        savedDevFd = ProcFs.devFd;
        ProcFs.procRoot = root.toString();
        ProcFs.linux = true;
        ProcFs.darwin = false;
        Files.createDirectories(root.resolve("self"));
    }

    @Test
    void residentSetSizeIsTheStatmResidentPagesTimesThePageSize() throws IOException {
        procfsFixture();
        Files.writeString(root.resolve("self/statm"), "5000 1234 100 0 0 0 0\n");
        long page = ProcFs.pageSize();
        assumeTrue(page > 0, "no page size on this JVM");
        assertEquals(1234 * page, ProcFs.residentSetSize(), "rss in bytes");
    }

    @Test
    void fdAndTaskCountsAreTheDirectoryEntryCounts() throws IOException {
        procfsFixture();
        Files.createDirectories(root.resolve("self/fd"));
        Files.createDirectories(root.resolve("self/task"));
        for (int i = 0; i < 3; i++) {
            Files.createFile(root.resolve("self/fd/" + i));
        }
        for (int i = 0; i < 5; i++) {
            Files.createFile(root.resolve("self/task/" + i));
        }
        assertEquals(3.0, ProcFs.openFdCount());
        assertEquals(5.0, ProcFs.taskCount());
    }

    @Test
    void nothingIsReadOffLinuxOrFromAMissingFile() throws IOException {
        procfsFixture(); // no files at all
        assertNull(ProcFs.residentSetSize());
        assertNull(ProcFs.openFdCount());
        assertNull(ProcFs.taskCount());

        Files.writeString(root.resolve("self/statm"), "garbage\n");
        assertNull(ProcFs.residentSetSize(), "an unparsable statm is unavailable, not a crash");

        ProcFs.linux = false;
        assertNull(ProcFs.residentSetSize());
        assertNull(ProcFs.openFdCount());
        assertNull(ProcFs.taskCount());
    }

    @Test
    void macOsCountsTheDescriptorsListedByDevFd() throws IOException {
        procfsFixture();
        ProcFs.linux = false;
        ProcFs.darwin = true;

        // A fixture directory stands in for /dev/fd: the count is the directory entry count.
        Path fds = root.resolve("dev-fd");
        Files.createDirectories(fds);
        for (int i = 0; i < 4; i++) {
            Files.createFile(fds.resolve("" + i));
        }
        ProcFs.devFd = fds.toString();
        assertEquals(4.0, ProcFs.openFdCount());

        // A listing that cannot be read yields null, never a crash or a guessed number.
        ProcFs.devFd = root.resolve("missing").toString();
        assertNull(ProcFs.openFdCount());

        // Linux keeps its procfs source even when the darwin flag is on too.
        ProcFs.linux = true;
        Files.createDirectories(root.resolve("self/fd"));
        Files.createFile(root.resolve("self/fd/0"));
        assertEquals(1.0, ProcFs.openFdCount(), "procfs wins over /dev/fd on Linux");

        // Neither platform flag (Windows): no source, null.
        ProcFs.linux = false;
        ProcFs.darwin = false;
        assertNull(ProcFs.openFdCount());
    }

    @Test
    void theRealDevFdDirectoryIsReadableOnMacOs() {
        assumeTrue(ProcFs.detectDarwin(), "not macOS");
        Double open = ProcFs.openFdCount();
        // The real /dev/fd of the test JVM: a positive count, or null if the OS refuses the listing - both are
        // acceptable answers, a crash or a non-positive number is not.
        assertTrue(open == null || open > 0, "open_fds = " + open);
    }

    @Test
    void pageSizeIsAPowerOfTwoOnThisJvm() {
        long page = ProcFs.pageSize();
        assumeTrue(page > 0, "no page size on this JVM");
        assertTrue(Long.bitCount(page) == 1, page + " is not a power of two");
        assertTrue(page >= 4096, page + " is too small for a page");
    }
}
