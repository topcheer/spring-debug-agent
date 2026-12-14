package allocprobe;

import java.util.ArrayList;
import java.util.List;

/**
 * Allocates on request in a thread of its own. Lives outside {@code com.debugagent} on purpose: the
 * allocation profile keeps the agent's own allocation out of its sites, and a test class in the agent's
 * packages would be counted as the agent's.
 */
public final class Allocator {

    private Allocator() {
    }

    /** Allocates about {@code bytesPerStep} bytes per step for {@code millis} milliseconds, in a new thread. */
    public static Thread allocateFor(long millis, int bytesPerStep) {
        Thread thread = new Thread(() -> {
            List<Object> keep = new ArrayList<>();
            long end = System.currentTimeMillis() + millis;
            while (System.currentTimeMillis() < end) {
                keep.add(new byte[bytesPerStep]);
                keep.add(new String(new char[256]));
                if (keep.size() > 64) {
                    keep.remove(0);
                }
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "allocprobe-allocator");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
