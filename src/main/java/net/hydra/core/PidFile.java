package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The note a core leaves for the next one: this server is running, and this is its process.
 *
 * <p>It is what makes an update of the core possible without restarting anybody's Minecraft server. A new
 * core cannot inherit the pipes of a process that is not its child, but it can find the process and take
 * over - and the pid file is the only thing the two cores need to agree on. It is deleted the moment the
 * server stops, so a file left behind means a crash rather than a running server.
 */
public final class PidFile {

    /** Hidden, because it is ours and not part of the server's own files. */
    public static final String NAME = ".running_pid";

    private PidFile() {
    }

    public static void write(Path directory, long pid) {
        try {
            AtomicFile.write(directory.resolve(NAME), Long.toString(pid));
        } catch (IOException e) {
            // Not being able to record the pid costs a takeover later, never the server itself.
            System.out.println("[hydra] could not write " + NAME + " in " + directory + ": " + e.getMessage());
        }
    }

    public static Optional<Long> read(Path directory) {
        Path file = directory.resolve(NAME);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
            return raw.isEmpty() ? Optional.empty() : Optional.of(Long.parseLong(raw));
        } catch (IOException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    public static void delete(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve(NAME));
        } catch (IOException ignored) {
            // A stale pid file is caught by the liveness check on the next read.
        }
    }

    /**
     * A pid that is alive and is a Java process.
     *
     * <p>The second half matters: pids are recycled, and adopting yesterday's Minecraft server because the
     * number now belongs to something else would put a stranger's process in the panel.
     */
    public static boolean isLiveJava(long pid) {
        if (pid <= 0) {
            return false;
        }
        return ProcessHandle.of(pid)
                .filter(ProcessHandle::isAlive)
                .filter(handle -> handle.info().command()
                        .map(command -> command.toLowerCase(java.util.Locale.ROOT).contains("java"))
                        .orElse(true))
                .isPresent();
    }
}