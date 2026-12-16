package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A server that is already running, taken over from a previous core.
 *
 * <p>This is what makes an update of the core itself possible without touching what it is running: the
 * Minecraft JVMs are children of the old process, and a new core cannot inherit their pipes - but it can
 * find them by pid, read the log file the server writes anyway, and talk to it over RCON, which is a socket
 * the server hosts itself. So the console, commands, stop and kill all keep working across an update, and
 * the players never notice one.
 *
 * <p>What it cannot do is stated instead of faked: the pipe is gone, so a server that has RCON switched off
 * cannot be sent a command by this runtime, and it says so rather than swallowing the command.
 */
public final class AdoptedRuntime implements ServerRuntime {

    /** How often the log file is read for new lines. */
    private static final long TAIL_INTERVAL_MILLIS = 1000L;

    /** How an RCON connection is opened, which the core knows and this class does not. */
    public interface RconFactory {
        Rcon open(Instance instance, Path directory) throws IOException;
    }

    private final Instance instance;
    private final Path directory;
    private final long pid;
    private final ConsoleBuffer console;
    private final List<Consumer<ServerState>> listeners = new CopyOnWriteArrayList<>();
    private final Path logFile;
    private final long startedAtMillis;
    private final RconFactory rconFactory;

    private volatile ServerState state = ServerState.RUNNING;
    private volatile long position;
    private volatile boolean closed;
    private volatile Thread tail;

    private AdoptedRuntime(Instance instance, Path directory, long pid, long startedAtMillis,
                           RconFactory rconFactory) {
        this.instance = instance;
        this.directory = directory;
        this.pid = pid;
        this.startedAtMillis = startedAtMillis;
        this.logFile = directory.resolve("logs").resolve("latest.log");
        this.console = new ConsoleBuffer(2_000);
        this.rconFactory = rconFactory;
        startTailing();
    }

    /**
     * Takes over a server if the pid file names a process that is really there and really Java.
     *
     * <p>A pid file left behind by a crash would otherwise resurrect a server that is gone, and a recycled pid
     * would put a stranger's process in the panel.
     */
    public static Optional<AdoptedRuntime> attach(Instance instance, Path directory, RconFactory rconFactory) {
        Optional<Long> pid = PidFile.read(directory);
        if (pid.isEmpty() || !PidFile.isLiveJava(pid.orElseThrow())) {
            PidFile.delete(directory);
            return Optional.empty();
        }
        long live = pid.orElseThrow();
        long started = ProcessHandle.of(live)
                .flatMap(handle -> handle.info().startInstant())
                .map(java.time.Instant::toEpochMilli)
                .orElse(System.currentTimeMillis());
        return Optional.of(new AdoptedRuntime(instance, directory, live, started, rconFactory));
    }

    /** Reads the log the server writes anyway, so a late console still sees the output. */
    private void startTailing() {
        Thread worker = new Thread(this::tailLoop, "hydra-adopted-" + instance.id());
        worker.setDaemon(true);
        this.tail = worker;
        worker.start();
    }

    private void tailLoop() {
        try {
            if (Files.isRegularFile(logFile)) {
                long size = Files.size(logFile);
                position = Math.max(0L, size - 64 * 1024L);
            }
        } catch (IOException ignored) {
            position = 0L;
        }
        while (!closed) {
            try {
                readNewLines();
                if (!isAlive()) {
                    console.append("[hydra] the adopted server process has exited");
                    changeState(ServerState.OFFLINE);
                    PidFile.delete(directory);
                    return;
                }
                Thread.sleep(TAIL_INTERVAL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                return;
            }
        }
    }

    private void readNewLines() {
        if (!Files.isRegularFile(logFile)) {
            return;
        }
        try (var channel = java.nio.channels.FileChannel.open(logFile, java.nio.file.StandardOpenOption.READ)) {
            long length = channel.size();
            if (length < position) {
                // The log was rotated under us; start again at its beginning.
                position = 0L;
            }
            if (length == position) {
                return;
            }
            channel.position(position);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate((int) Math.min(1 << 20, length - position));
            int read = channel.read(buffer);
            if (read <= 0) {
                return;
            }
            position += read;
            buffer.flip();
            String text = StandardCharsets.UTF_8.decode(buffer).toString();
            for (String line : text.split("\\R")) {
                if (!line.isBlank()) {
                    console.append(Ansi.coloured(line));
                }
            }
        } catch (IOException ignored) {
            // A log we cannot read this time is retried on the next pass.
        }
    }

    @Override
    public Instance instance() {
        return instance;
    }

    @Override
    public ServerState state() {
        return state;
    }

    @Override
    public long pid() {
        return pid;
    }

    @Override
    public boolean isAlive() {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Override
    public long startedAtMillis() {
        return startedAtMillis;
    }

    @Override
    public Optional<Integer> exitCode() {
        return Optional.empty();
    }

    @Override
    public ConsoleBuffer console() {
        return console;
    }

    @Override
    public void start() throws IOException {
        throw new IOException("server <" + instance.id() + "> is already running (it was taken over with pid "
                + pid + "); stop it before starting it again");
    }

    /**
     * Stops the server the only way a process without its pipe can be asked nicely: RCON, then a signal.
     */
    @Override
    public void stop(Duration grace) {
        if (state != ServerState.RUNNING || !isAlive()) {
            return;
        }
        changeState(ServerState.STOPPING);
        boolean asked = false;
        try (Rcon rcon = rconFactory.open(instance, directory)) {
            rcon.command("stop");
            asked = true;
        } catch (IOException | RuntimeException e) {
            // No RCON: the signal below is the only way left, and it is said in the console.
            console.append("[hydra] this server was taken over and has no RCON, so it is being signalled to stop"
                    + " instead of being asked");
        }
        long deadline = System.currentTimeMillis() + Math.max(1_000L, grace.toMillis());
        while (isAlive() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (isAlive()) {
            // The whole tree, captured before anything is signalled: what a container records is often a launcher -
            // a shell, or a shim that starts the real JVM as its child - and a signal to that one process leaves the
            // server running under a parent that is gone. That is how a stop ended with the panel believing a server
            // was offline while it was still playing, and why only `kill` worked.
            java.util.List<ProcessHandle> tree = treeOf(pid);
            tree.forEach(ProcessHandle::destroy);
            console.append("[hydra] asked " + tree.size() + " process(es) to stop");
            long hardDeadline = System.currentTimeMillis() + 10_000L;
            while (System.currentTimeMillis() < hardDeadline && anyAlive(tree)) {
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (anyAlive(tree)) {
                killTree(tree);
                return;
            }
        }
        console.append(asked ? "[hydra] server stopped" : "[hydra] server stopped by signal");
        changeState(ServerState.OFFLINE);
        PidFile.delete(directory);
    }

    @Override
    public void kill() {
        killTree(treeOf(pid));
    }

    /**
     * Every process this server owns, the recorded one included, captured while it can still be walked.
     *
     * <p>The tree has to be taken before anything is signalled: once a launcher dies its children can no longer be
     * found through it, and they are exactly what is left holding the port.
     */
    private static java.util.List<ProcessHandle> treeOf(long root) {
        return ProcessHandle.of(root).map(handle -> {
            java.util.List<ProcessHandle> all = new java.util.ArrayList<>();
            handle.descendants().forEach(all::add);
            all.add(handle);
            return all;
        }).orElseGet(java.util.List::of);
    }

    private static boolean anyAlive(java.util.List<ProcessHandle> tree) {
        return tree.stream().anyMatch(ProcessHandle::isAlive);
    }

    /** The forceful end, whole tree, with the notice an operator has always seen. */
    private void killTree(java.util.List<ProcessHandle> tree) {
        tree.forEach(ProcessHandle::destroyForcibly);
        console.append("[hydra] server killed");
        changeState(ServerState.OFFLINE);
        PidFile.delete(directory);
    }

    @Override
    public void command(String line) throws IOException {
        if (line == null || line.isBlank()) {
            return;
        }
        if (state != ServerState.RUNNING || !isAlive()) {
            throw new IOException("server <" + instance.id() + "> is not running");
        }
        try (Rcon rcon = rconFactory.open(instance, directory)) {
            rcon.command(line);
        } catch (IOException e) {
            // The factory refuses when there is no usable RCON; the pipe a real child has is not available to a
            // runtime that took the server over, and pretending otherwise would lose the command silently.
            throw new IOException("this server was taken over by a core update, so its console can only be"
                    + " written to over RCON, and RCON is not usable: " + e.getMessage(), e);
        }
    }

    @Override
    public void addStateListener(Consumer<ServerState> listener) {
        listeners.add(listener);
    }

    /**
     * Not this core's to end: it was started by the core this one replaced, and it has to survive this one
     * being ended or replaced in turn.
     */
    @Override
    public boolean startedByThisCore() {
        return false;
    }

    private void changeState(ServerState next) {
        if (state == next) {
            return;
        }
        state = next;
        for (Consumer<ServerState> listener : List.copyOf(listeners)) {
            listener.accept(next);
        }
    }

    @Override
    public void close() {
        // Closing the runtime of an adopted server must not stop the server: the whole point of the takeover
        // is that it keeps running while cores come and go.
        closed = true;
        Thread worker = tail;
        if (worker != null) {
            worker.interrupt();
            tail = null;
        }
    }
}