package net.hydra.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One Minecraft server as one child process.
 *
 * <p>The whole point of the core is that a host which allows a single server can still run
 * many, so this class is where the promise is kept or broken. Two rules are absolute:
 *
 * <ul>
 *   <li>Nothing a server spawns may outlive it. Stop and kill walk the descendant tree, so a
 *       wrapper script or a forked helper cannot stay behind holding the port or the world
 *       files.</li>
 *   <li>The core's own heap must not depend on how loud a server is. Output lands in a
 *       bounded ring buffer, and a reader that cannot keep up drops its own oldest lines
 *       instead of applying backpressure to the server.</li>
 * </ul>
 *
 * <p>Standard error is merged into standard output deliberately: a JVM crash trace belongs in
 * the same log, in the same order, as the lines around it.
 */
public final class SubprocessRuntime implements ServerRuntime {

    /** Newest lines kept for a late reader (a panel opening the console). */
    public static final int DEFAULT_CONSOLE_CAPACITY = 2000;

    /** How long to wait for a process to die after it has been asked to terminate. */
    private static final Duration TERMINATE_GRACE = Duration.ofSeconds(5);

    /**
     * How long the last lines of a dead child are given to arrive before the console is told about the exit.
     * Bounded on purpose: whatever else holds the pipe must not decide when the state changes.
     */
    private static final Duration TAIL_GRACE = Duration.ofSeconds(1);

    private final Instance instance;
    private final Path directory;
    private final CommandFactory commandFactory;
    private final ConsoleBuffer console;
    private final CopyOnWriteArrayList<Consumer<ServerState>> stateListeners = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();
    /** Guards writes to stdin so two commands cannot be spliced into one line. */
    private final Object stdinLock = new Object();

    private Process process;
    private BufferedWriter stdin;
    /** The thread that waits for the process and owns the OFFLINE transition. */
    private Thread pump;
    /** The thread that pours the child's output into the console; it may outlive the process. */
    private volatile Thread drainer;
    private ServerState state = ServerState.OFFLINE;
    private Integer exitCode;
    /** Set when a core update handed this server over: the process is no longer ours to stop. */
    private volatile boolean released;
    private long startedAtMillis;

    /**
     * The command line a child is started with, built at the moment it starts.
     *
     * <p>It may throw because building it may need something that is not here yet: the JVM for this server's
     * Java version, which can mean a download. Doing that when the runtime is *created* instead would put it
     * inside whatever request first touched the server - a page view, a backup, a console line - and answer
     * to a browser that gave up long before the download finished. A start is the one place allowed to wait
     * for it, which is why it is asked here and nowhere else.
     */
    @FunctionalInterface
    public interface CommandFactory {
        List<String> build() throws IOException;
    }

    /** Where the JVM for a child comes from; asked for at start, never before. See {@link CommandFactory}. */
    @FunctionalInterface
    public interface JavaExecutable {
        Path resolve() throws IOException;
    }

    public SubprocessRuntime(Instance instance, Path directory, CommandFactory commandFactory) {
        this(instance, directory, commandFactory, DEFAULT_CONSOLE_CAPACITY);
    }

    public SubprocessRuntime(Instance instance, Path directory, CommandFactory commandFactory,
                             int consoleCapacity) {
        this.instance = Objects.requireNonNull(instance, "instance");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.commandFactory = Objects.requireNonNull(commandFactory, "commandFactory");
        this.console = new ConsoleBuffer(consoleCapacity);
    }

    /** The production wiring: a real Minecraft server jar run by the given JVM. */
    public static SubprocessRuntime of(Instance instance, Path directory, Path javaExecutable) {
        Objects.requireNonNull(javaExecutable, "javaExecutable");
        return of(instance, directory, () -> javaExecutable);
    }

    /**
     * The same, with the JVM resolved when the child is about to start.
     *
     * <p>This is the wiring a core uses when a JVM may have to be fetched first: nothing resolves it until
     * something actually starts, so showing a server to an operator costs nothing.
     */
    public static SubprocessRuntime of(Instance instance, Path directory, JavaExecutable javaExecutable) {
        Objects.requireNonNull(javaExecutable, "javaExecutable");
        return new SubprocessRuntime(instance, directory,
                () -> MinecraftCommand.build(javaExecutable.resolve(), instance, directory));
    }

    @Override
    public Instance instance() {
        return instance;
    }

    @Override
    public ServerState state() {
        synchronized (lock) {
            return state;
        }
    }

    @Override
    public long pid() {
        synchronized (lock) {
            return process == null ? -1 : process.pid();
        }
    }

    @Override
    public boolean isAlive() {
        synchronized (lock) {
            return process != null && process.isAlive();
        }
    }

    @Override
    public long startedAtMillis() {
        synchronized (lock) {
            return startedAtMillis;
        }
    }

    @Override
    public Optional<Integer> exitCode() {
        synchronized (lock) {
            return Optional.ofNullable(exitCode);
        }
    }

    @Override
    public ConsoleBuffer console() {
        return console;
    }

    @Override
    public void start() throws IOException {
        List<String> command = commandFactory.build();
        synchronized (lock) {
            if (state != ServerState.OFFLINE) {
                throw new IllegalStateException("server " + instance.id() + " is already " + state.wire());
            }
            exitCode = null;
        }
        changeState(ServerState.STARTING);

        Process started;
        try {
            started = new ProcessBuilder(command)
                    .directory(directory.toFile())
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException e) {
            changeState(ServerState.OFFLINE);
            throw e;
        }

        // Recorded before the state changes: a core that is replaced while this server runs has to be able to
        // find it, and the file is the only thing the two cores share.
        PidFile.write(directory, started.pid());
        synchronized (lock) {
            process = started;
            stdin = new BufferedWriter(new OutputStreamWriter(started.getOutputStream(), StandardCharsets.UTF_8));
            startedAtMillis = System.currentTimeMillis();
            Thread waiter = new Thread(() -> awaitExitOf(started), "hydra-" + instance.id() + "-process");
            waiter.setDaemon(true);
            pump = waiter;
            waiter.start();
            // Inside the monitor: the waiter cannot slip its OFFLINE transition in before this.
            changeState(ServerState.RUNNING);
        }
    }

    @Override
    public void release() {
        released = true;
    }

    @Override
    public void stop(Duration grace) {
        if (released) {
            return;
        }
        Process current;
        synchronized (lock) {
            current = process;
            if (current == null) {
                return;
            }
        }
        changeState(ServerState.STOPPING);
        writeQuietly("stop");

        if (awaitExit(current, grace)) {
            joinPump();
            return;
        }
        // It did not honour the console command: ask the whole tree to terminate, then insist.
        terminateTree(current, false);
        if (awaitExit(current, TERMINATE_GRACE)) {
            joinPump();
            return;
        }
        terminateTree(current, true);
        joinPump();
    }

    @Override
    public void kill() {
        if (released) {
            return;
        }
        Process current;
        synchronized (lock) {
            current = process;
        }
        if (current == null) {
            return;
        }
        terminateTree(current, true);
        joinPump();
    }

    @Override
    public void command(String line) throws IOException {
        Objects.requireNonNull(line, "line");
        if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("a command must be a single line");
        }
        synchronized (stdinLock) {
            BufferedWriter writer;
            synchronized (lock) {
                if (state == ServerState.OFFLINE || stdin == null) {
                    throw new IOException("server " + instance.id() + " is not running");
                }
                writer = stdin;
            }
            writer.write(line);
            writer.newLine();
            writer.flush();
        }
    }

    @Override
    public void addStateListener(Consumer<ServerState> listener) {
        stateListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    @Override
    public void close() {
        if (released) {
            // A handed-over server keeps running and keeps its pipe drained: this object is only a reader now.
            return;
        }
        kill();
        joinDrainer();
        console.close();
    }

    /**
     * Waits for the process to exit, then records it. This thread is the single owner of the OFFLINE
     * transition, and it keys off the *process*, never off the pipe.
     *
     * <p>Reading the output to its end used to be what ended a run, which made the panel's idea of the state
     * depend on the last writer of the child's standard output closing it. A grandchild that inherits that
     * output - a wrapper script, a launcher that execs the real server, a mod that spawns something - keeps the
     * pipe open after the server itself is gone, and the panel would then show a server that is dead as
     * `stopping` for as long as that other process lives, refusing to start it again. The state follows the
     * process; draining the output is a separate, patient thread.
     */
    private void awaitExitOf(Process source) {
        Thread drainer = new Thread(() -> drain(source), "hydra-" + instance.id() + "-output");
        drainer.setDaemon(true);
        this.drainer = drainer;
        drainer.start();

        try {
            source.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int code = source.isAlive() ? -1 : source.exitValue();

        synchronized (lock) {
            if (process != source) {
                return;
            }
            process = null;
            stdin = null;
            exitCode = code;
        }
        PidFile.delete(directory);
        // The last lines are usually already drained; a short grace keeps them in order without making the
        // state wait for whatever else may be holding the pipe.
        try {
            drainer.join(TAIL_GRACE.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        console.append("[hydra] server stopped with exit code " + code);
        changeState(ServerState.OFFLINE);
    }

    /**
     * Pours the child's output into the console, for as long as the child (or anything holding its output) has
     * more to say. Output arriving after this runtime has moved on to a new run is drained and dropped, so an
     * orphaned grandchild cannot write into a console that is no longer its own.
     */
    private void drain(Process source) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(source.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (drainer == Thread.currentThread()) {
                    console.append(line);
                }
            }
        } catch (IOException e) {
            // The pipe died with the process; the exit handling above is the source of truth.
        }
    }

    private void changeState(ServerState next) {
        List<Consumer<ServerState>> listeners;
        synchronized (lock) {
            if (state == next) {
                return;
            }
            state = next;
            listeners = List.copyOf(stateListeners);
        }
        for (Consumer<ServerState> listener : listeners) {
            listener.accept(next);
        }
    }

    private void writeQuietly(String line) {
        try {
            command(line);
        } catch (IOException e) {
            // The server may already be gone; the termination path below is what matters.
        }
    }

    private boolean awaitExit(Process target, Duration timeout) {
        try {
            return target.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void joinPump() {
        Thread thread;
        synchronized (lock) {
            thread = pump;
        }
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(TERMINATE_GRACE.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Lets the drainer finish what is already in the pipe before the console is closed under it. */
    private void joinDrainer() {
        Thread thread = drainer;
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(TERMINATE_GRACE.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        drainer = null;
    }

    /** Signals every descendant, then the process itself, so nothing is left holding a port. */
    private static void terminateTree(Process process, boolean force) {
        List<ProcessHandle> descendants;
        try {
            descendants = process.descendants().toList();
        } catch (UnsupportedOperationException e) {
            descendants = List.of();
        }
        for (ProcessHandle handle : descendants) {
            signal(handle, force);
        }
        signal(process.toHandle(), force);
    }

    private static void signal(ProcessHandle handle, boolean force) {
        if (force) {
            handle.destroyForcibly();
        } else {
            handle.destroy();
        }
    }
}