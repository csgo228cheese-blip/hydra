package net.hydra;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A stand-in for the core's own shutdown: a stop the host asked for, started on a thread nothing waits for.
 *
 * <p>Not part of the shipped jar: test sources only. It lives in its own JVM because the thing it demonstrates is
 * when that JVM is allowed to end, which cannot be observed from inside the JVM running the test: the core's
 * console thread is a daemon, so the moment the panel's threads are gone the process may exit - in the middle of
 * asking the servers to stop.
 */
public final class StopGuardProbe {

    private StopGuardProbe() {
    }

    public static void main(String[] args) throws Exception {
        Path marker = Path.of(args[0]);
        // The console thread exactly as the core has it: a daemon that nothing else waits for.
        Thread console = new Thread(() -> Launcher.holdingTheProcessOpen(() -> {
            try {
                note(marker, "stopping");
                Thread.sleep(1_500L);
                note(marker, "stopped");
            } catch (java.io.IOException | InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }).run(), "probe-console");
        console.setDaemon(true);
        console.start();
        // And the main thread, which returns the moment the panel it was joining on is gone.
        Thread.sleep(300L);
        note(marker, "main-returned");
    }

    private static void note(Path marker, String line) throws java.io.IOException {
        Files.writeString(marker, line + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
