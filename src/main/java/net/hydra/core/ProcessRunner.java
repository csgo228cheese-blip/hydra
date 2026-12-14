package net.hydra.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs a program to completion and hands back its output and exit code.
 *
 * <p>This exists for installers: a Forge or NeoForge install is a program that downloads and writes for
 * a minute or two, and the only honest way to know it worked is to read every line it printed and the
 * code it exited with. It is deliberately not {@link SubprocessRuntime}: nothing here is a server, and
 * nothing here should appear in the panel as one.
 */
public final class ProcessRunner {

    private ProcessRunner() {
    }

    /**
     * Runs {@code command} in {@code directory}, feeding every line to {@code output}.
     *
     * @return the exit code
     * @throws IOException when the program cannot be started, does not finish within {@code timeout},
     *                     or the wait is interrupted (a shutdown must not block on an installer)
     */
    public static int run(List<String> command, Path directory, Duration timeout, Consumer<String> output)
            throws IOException {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(timeout, "timeout");
        Consumer<String> sink = output == null ? line -> { } : output;

        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("could not start " + String.join(" ", command) + ": " + e.getMessage(), e);
        }

        Thread reader = new Thread(() -> pump(process, sink), "hydra-runner");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            terminate(process);
            throw new IOException("interrupted while waiting for " + command.get(0), e);
        }
        if (!finished) {
            terminate(process);
            throw new IOException("the program did not finish within " + timeout.toSeconds() + "s: " + command.get(0));
        }
        try {
            reader.join(Duration.ofSeconds(10).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return process.exitValue();
    }

    private static void pump(Process process, Consumer<String> sink) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sink.accept(line);
            }
        } catch (IOException e) {
            // The stream ends with the process; the exit code is the verdict.
        }
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        // The caller is usually about to move or delete the directory the program ran in; returning before the
        // process is really gone leaves it holding that directory for a moment.
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}