package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.hydra.testing.TestProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs a program to completion and hands back its output and its exit code. This is how a Forge or
 * NeoForge installer is executed, so "it finished" has to mean "it finished and said so", not "the
 * call returned".
 */
class ProcessRunnerTest {

    private static final Path JAVA = Path.of(System.getProperty("java.home")).resolve("bin")
            .resolve(System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");

    private static List<String> command(String mode, String argument) {
        return List.of(JAVA.toString(), "-cp", System.getProperty("java.class.path"),
                TestProcess.class.getName(), mode, argument);
    }

    @Test
    void theOutputIsStreamedAndTheExitCodeIsReturned(@TempDir Path dir) throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();

        int exit = ProcessRunner.run(command("fail", "3"), dir, Duration.ofSeconds(30), lines::add);

        assertEquals(3, exit);
        assertTrue(lines.contains("READY"), "every line the program printed must reach the consumer: " + lines);
    }

    @Test
    void aProgramThatCannotBeStartedFailsInsteadOfPretendingItRan(@TempDir Path dir) {
        IOException error = assertThrows(IOException.class, () -> ProcessRunner.run(
                List.of("this-program-does-not-exist-anywhere"), dir, Duration.ofSeconds(5), line -> { }));

        assertTrue(error.getMessage().contains("this-program-does-not-exist-anywhere"), error.getMessage());
    }

    @Test
    void aProgramThatNeverFinishesIsKilledWhenTheTimeoutExpires(@TempDir Path dir) {
        long started = System.currentTimeMillis();

        IOException error = assertThrows(IOException.class, () -> ProcessRunner.run(
                command("sleep", "60000"), dir, Duration.ofMillis(300), line -> { }));

        assertTrue(System.currentTimeMillis() - started < 20_000, "the runner must not wait forever");
        assertTrue(error.getMessage().contains("did not finish") || error.getMessage().contains("timed out"),
                error.getMessage());
    }

    @Test
    void theWorkingDirectoryIsTheOneItIsGiven(@TempDir Path dir) throws Exception {
        // The fake server writes nothing, so what proves the directory is the process itself: a program
        // that cannot be launched from a directory that does not exist.
        Path missing = dir.resolve("not-here");
        assertThrows(IOException.class, () -> ProcessRunner.run(command("sleep", "1"), missing,
                Duration.ofSeconds(5), line -> { }));

        int exit = ProcessRunner.run(command("fail", "0"), dir, Duration.ofSeconds(30), line -> { });
        assertEquals(0, exit);
    }

    @Test
    void anEmptyOutputIsNotAnError(@TempDir Path dir) throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();

        ProcessRunner.run(command("fail", "0"), dir, Duration.ofSeconds(30), lines::add);

        assertFalse(lines.isEmpty(), "READY is printed even by the trivial program");
    }
}