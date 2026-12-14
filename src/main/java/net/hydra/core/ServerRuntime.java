package net.hydra.core;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * One running (or startable) server, from the point of view of everything above it.
 *
 * <p>This is the seam that keeps the control plane honest. Stage 1 has exactly one
 * implementation - {@link SubprocessRuntime}, one child process per server - because the
 * hosting we target allows subprocesses. A host that forbids them needs a different engine
 * (several worlds inside a single JVM), and that engine can only be dropped in if the API
 * layer never learned how a server is actually run. So nothing above this interface may
 * mention processes, pids or `ProcessBuilder`.
 */
public interface ServerRuntime extends AutoCloseable {

    Instance instance();

    ServerState state();

    /** The operating-system process id, or -1 when the server is not running. */
    long pid();

    boolean isAlive();

    /** When the current run started, in epoch milliseconds; 0 before the first start. */
    long startedAtMillis();

    /** The exit code of the last run, once it has ended. */
    Optional<Integer> exitCode();

    ConsoleBuffer console();

    /**
     * Starts the server.
     *
     * @throws IllegalStateException when it is already running
     * @throws IOException           when the process could not be started, in which case the
     *                               runtime is left offline rather than half-started
     */
    void start() throws IOException;

    /**
     * Stops the server gracefully: asks it to stop, waits, then terminates first the tree and
     * finally forcefully. Returns when the server is gone or when it refused every request.
     * Stopping a server that is not running is a no-op.
     */
    void stop(Duration grace);

    /** Terminates the server and everything it spawned, immediately. */
    void kill();

    /**
     * Writes one line to the server's standard input.
     *
     * @throws IOException when the server is not running - a command that cannot be delivered
     *                     must not look delivered
     */
    void command(String line) throws IOException;

    /** Registers a listener for state changes; listeners run on the thread that caused them. */
    void addStateListener(Consumer<ServerState> listener);

    /**
     * Whether this core is the one that started the server, and therefore whether ending the core stops it.
     *
     * <p>False for a server taken over from a previous core: that server is not ours to end, which is the
     * whole point of the takeover.
     */
    default boolean startedByThisCore() {
        return true;
    }

    /**
     * Lets go of a server without touching it.
     *
     * <p>Used when the core itself is being replaced: the process belongs to the new core from here on, and a
     * later stop() or close() on this object must not reach it. On Linux the old process also keeps draining
     * the child's standard output, because a closed pipe is a server that dies of a broken one.
     */
    default void release() {
    }

    /** Stops the server if it runs, and releases the console. */
    @Override
    void close();
}
