package net.hydra.core;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.time.Duration;

/**
 * Gives back the heap a quiet panel is not using.
 *
 * <p>A JVM keeps the heap it has committed: the collector has to run before it uncommits anything, and a quiet
 * panel allocates almost nothing, so no collection happens. The pages stay committed and resident, and a
 * container counts them against its limit - which is how a panel with a fifteen-megabyte working set sits in
 * several hundred megabytes of memory while doing nothing at all.
 *
 * <p>So a panel that is quiet asks for that collection itself, deliberately, and only when it is quiet: no server
 * running, nothing asked for minutes, and a heap holding several times what is alive. The pause is then the only
 * cost, and there is nobody there to notice it.
 */
public final class MemoryTrim {

    /** How long nothing has to happen before the heap is trimmed. */
    public static final long QUIET_MILLIS = Duration.ofMinutes(5).toMillis();

    /** How much of the committed heap has to be unused before a collection is worth its pause. */
    private static final long SPARE_BYTES = 64L * 1024 * 1024;

    private MemoryTrim() {
    }

    /**
     * Whether a trim is worth its pause.
     *
     * @param usedBytes      what is alive in the heap
     * @param committedBytes what the collector has committed from the operating system
     * @param runningServers how many servers are running, because their work shares this heap
     * @param quietMillis    how long nothing has asked this panel for anything
     */
    public static boolean shouldTrim(long usedBytes, long committedBytes, int runningServers, long quietMillis) {
        if (runningServers > 0) {
            // A running server is working in this heap; a collection is its operator's cost, not ours to take.
            return false;
        }
        if (quietMillis < QUIET_MILLIS) {
            // Somebody is using the panel; the pause would land on them.
            return false;
        }
        return usedBytes > 0 && committedBytes > usedBytes * 4 + SPARE_BYTES;
    }

    /**
     * Runs that collection and says what it gave back, so an operator sees the panel breathe rather than
     * wondering why its memory moved.
     *
     * @return the bytes the operating system got back
     */
    public static long trim() {
        MemoryUsage before = heap();
        System.gc();
        // A full collection uncommits as it finishes; the short wait is for the accounting to settle.
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        MemoryUsage after = heap();
        long freed = before.getCommitted() - after.getCommitted();
        if (freed > 0) {
            System.out.println("[hydra] the panel is idle; " + (freed / (1024 * 1024)) + " MB of heap was given"
                    + " back (" + (after.getCommitted() / (1024 * 1024)) + " MB committed, "
                    + (after.getUsed() / (1024 * 1024)) + " MB in use)");
        }
        return freed;
    }

    /** The heap as the operating system sees it. */
    public static MemoryUsage heap() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    }

    /** The largest heap this JVM may ever commit, which is what its start command decided. */
    public static long maxHeap() {
        return heap().getMax();
    }
}