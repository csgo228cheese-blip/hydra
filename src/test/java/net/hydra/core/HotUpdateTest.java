package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Replacing the core while it runs, and the two halves that make it possible: a running server leaves a pid
 * file behind, and a new core takes it over instead of restarting it.
 */
class HotUpdateTest {

    private static final String TEST_PROCESS = net.hydra.testing.TestProcess.class.getName();

    private static String javaExecutable() {
        return System.getProperty("java.home") + (System.getProperty("os.name").toLowerCase().contains("win")
                ? "\\bin\\java.exe" : "/bin/java");
    }

    /** A real Java process, so the liveness and command-line checks are exercised for real. */
    private static Process javaSleep(long millis) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(TEST_PROCESS);
        command.add("sleep");
        command.add(String.valueOf(millis));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static void waitForLogLine(ConsoleBuffer console, String needle) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (console.tail(400).stream().anyMatch(line -> line.contains(needle))) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new AssertionError("the console never showed <" + needle + ">: " + console.tail(400));
    }

    @Test
    void thePidFileSurvivesTheRunAndIsRemovedWithIt(@TempDir Path directory) throws Exception {
        PidFile.write(directory, 4242L);
        assertEquals(4242L, PidFile.read(directory).orElseThrow());
        PidFile.delete(directory);
        assertTrue(PidFile.read(directory).isEmpty());
    }

    @Test
    void aPidIsOnlyAdoptedWhenItIsAliveAndJava() {
        assertTrue(PidFile.isLiveJava(ProcessHandle.current().pid()),
                "this JVM is the one thing the check must accept");
        assertFalse(PidFile.isLiveJava(0L), "no process has pid zero");
        assertFalse(PidFile.isLiveJava(999_999_999L), "a pid that cannot exist");
    }

    @Test
    void aRuntimeRecordsItsPidAndClearsItWhenTheServerStops(@TempDir Path directory) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        List<String> command = List.of(javaExecutable(), "-cp", System.getProperty("java.class.path"),
                TEST_PROCESS, "echo");
        SubprocessRuntime runtime = new SubprocessRuntime(instance, directory, () -> command, 500);
        try {
            runtime.start();
            long recorded = PidFile.read(directory).orElseThrow();
            assertEquals(runtime.pid(), recorded,
                    "the pid file is what a core that replaces this one has to find");
            assertTrue(PidFile.isLiveJava(recorded));
        } finally {
            runtime.stop(Duration.ofSeconds(5));
        }
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline && PidFile.read(directory).isPresent()) {
            Thread.sleep(100L);
        }
        assertTrue(PidFile.read(directory).isEmpty(),
                "a stopped server must not leave a pid file behind: it would be adopted as if it were running");
    }

    @Test
    void aRunningServerIsTakenOverWithItsLogAsItsConsole(@TempDir Path directory) throws Exception {
        Process child = javaSleep(120_000L);
        try {
            Path logs = Files.createDirectories(directory.resolve("logs"));
            Files.writeString(logs.resolve("latest.log"), "already on disk\n");
            PidFile.write(directory, child.pid());
            Instance instance = Instance.server("survival", 25566);

            // RCON is not there for this stand-in, which is a real case: the runtime says so instead of hiding it.
            AdoptedRuntime runtime = AdoptedRuntime.attach(instance, directory, (inst, dir) -> {
                throw new IOException("no RCON was enabled for this server");
            }).orElseThrow();

            assertEquals(child.pid(), runtime.pid());
            assertEquals(ServerState.RUNNING, runtime.state());
            assertTrue(runtime.isAlive());

            Files.writeString(logs.resolve("latest.log"), "already on disk\nthe server is still playing\n");
            waitForLogLine(runtime.console(), "the server is still playing");

            assertThrows(IOException.class, () -> runtime.command("say hi"));
            try {
                runtime.command("say hi");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("taken over"), e.getMessage());
                assertTrue(e.getMessage().contains("restart it once from the panel"),
                        "the message says what to do about it: " + e.getMessage());
            }

            runtime.release();
            runtime.close();
            assertTrue(child.isAlive(),
                    "letting go of a taken-over server must never stop it: that is the entire point");
        } finally {
            child.destroyForcibly();
        }
    }

    /**
     * A taken-over server that has no RCON is signalled at once, not after the window a server that answered is
     * given.
     *
     * <p>Without RCON there is no pipe and nothing to ask, so waiting is waiting for an answer nobody requested:
     * a stop typed into the hosting console then does nothing at all for ten minutes, which is what a live
     * deployment hit. The window still belongs to the save the signal starts - that is why the grace is ten
     * minutes rather than ten seconds - so this pins only that the signal is not held back until the window ends.
     */
    @Test
    void stoppingATakenOverServerWithoutRconSignalsItInsteadOfWaitingOutTheWindow(@TempDir Path directory)
            throws Exception {
        Process child = javaSleep(600_000L);
        try {
            Files.createDirectories(directory.resolve("logs"));
            PidFile.write(directory, child.pid());
            Instance instance = Instance.server("survival", 25566);
            AdoptedRuntime runtime = AdoptedRuntime.attach(instance, directory, (inst, dir) -> {
                throw new IOException("no RCON was enabled for this server");
            }).orElseThrow();

            long began = System.currentTimeMillis();
            // Twenty seconds stands in for the ten minutes the core gives a server that was actually asked.
            runtime.stop(Duration.ofSeconds(20));
            long took = System.currentTimeMillis() - began;

            assertTrue(took < 8_000L,
                    "nothing was asked, so the signal must not wait for the window: took " + took + " ms");
            assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS),
                    "the signalled process must be gone");
            assertEquals(ServerState.OFFLINE, runtime.state());
            assertTrue(PidFile.read(directory).isEmpty(), "a stopped server must not be adopted again");
        } finally {
            child.destroyForcibly();
        }
    }

    /**
     * An adopted server whose settings have no RCON says so, in its own console, with the way out.
     *
     * <p>Its pipe belonged to the core that started it, so RCON is the only way to write to it; with RCON off the
     * console can be read and not written, and an operator who is not told that finds out when a command is
     * refused. One restart from the panel writes RCON on and the console is writable from then on.
     */
    @Test
    void anAdoptedServerWithRconOffSaysItsConsoleIsReadOnly(@TempDir Path root) throws Exception {
        Process child = javaSleep(120_000L);
        Core core = Core.withJavaExecutable(root, CoreConfig.load(root.resolve(CoreConfig.CONFIG_FILE_NAME),
                java.util.Map.of()), Path.of(javaExecutable()));
        try {
            core.create(Instance.server("survival", 25566));
            Path directory = core.instanceDirectory("survival");
            Files.writeString(directory.resolve("server.properties"), "enable-rcon=false\n");
            PidFile.write(directory, child.pid());

            assertEquals(1, core.adoptRunning().size());

            String said = String.join("\n", core.runtime("survival").orElseThrow().console().tail(20));
            assertTrue(said.contains("console can only be read"), said);
            assertTrue(said.contains("Restarting it once from the panel"), said);
        } finally {
            core.close();
            child.destroyForcibly();
        }
    }

    /**
     * Ending the core stops the servers it took over as well.
     *
     * <p>They run inside this container, so the container ending ends them either way - the only question is
     * whether they are asked first or SIGKILLed. A world cut off in the middle of a save is damage, so they are
     * asked. A server that was handed on to a newer core has been released by then, and a stop on a released
     * runtime does nothing at all.
     */
    @Test
    void endingTheCoreStopsEvenTheServerItTookOver(@TempDir Path root) throws Exception {
        Process child = javaSleep(600_000L);
        Core core = Core.withJavaExecutable(root, CoreConfig.load(root.resolve(CoreConfig.CONFIG_FILE_NAME),
                java.util.Map.of()), Path.of(javaExecutable()));
        try {
            core.create(Instance.server("survival", 25566));
            Path directory = core.instanceDirectory("survival");
            Files.createDirectories(directory);
            PidFile.write(directory, child.pid());
            assertEquals(1, core.adoptRunning().size(), "the running server is the one that gets adopted");

            core.close();

            assertTrue(child.waitFor(15, java.util.concurrent.TimeUnit.SECONDS),
                    "a server inside a container that is ending must be asked to stop, not killed with it");
        } finally {
            core.close();
            child.destroyForcibly();
        }
    }

    @Test
    void aStalePidFileIsCleanedUpRatherThanAdopted(@TempDir Path directory) throws Exception {
        PidFile.write(directory, 999_999_999L);
        Instance instance = Instance.server("survival", 25566);

        assertTrue(AdoptedRuntime.attach(instance, directory, (inst, dir) -> {
            throw new IOException("never reached");
        }).isEmpty());
        assertTrue(PidFile.read(directory).isEmpty(), "a pid that is gone is not a running server");
    }

    @Test
    void aJarThatDoesNotStartIsRefusedBeforeAnythingIsReplaced(@TempDir Path root) throws Exception {
        Path notAJar = root.resolve("server.jar");
        Files.writeString(notAJar, "this is not a jar at all", StandardCharsets.UTF_8);

        CoreException error = assertThrows(CoreException.class,
                () -> HotUpdate.plan(notAJar, Path.of(javaExecutable()), root));

        assertTrue(error.getMessage().contains("does not start") || error.getMessage().contains("could not"),
                error.getMessage());
    }

    @Test
    void aMissingFileIsRefused(@TempDir Path root) {
        CoreException error = assertThrows(CoreException.class,
                () -> HotUpdate.plan(root.resolve("absent.jar"), Path.of(javaExecutable()), root));
        assertTrue(error.getMessage().contains("no file"), error.getMessage());
    }

    @Test
    void theHandoverWaitsForTheSuccessorToAnnounceItself(@TempDir Path root) throws Exception {
        String token = UUID.randomUUID().toString();
        List<String> stopped = new ArrayList<>();
        // The stand-in successor behaves like the real one: it writes the ready file with the token it was given.
        Process successor = javaSleep(120_000L);
        HotUpdate.Spawner spawner = (command, directory, handedToken) -> {
            try {
                Path ready = root.resolve("runtime").resolve(HotUpdate.READY_FILE);
                Files.createDirectories(ready.getParent());
                Files.writeString(ready, handedToken);
            } catch (IOException e) {
                throw new IOException(e);
            }
            return successor;
        };

        HotUpdate.Outcome outcome = HotUpdate.takeOver(List.of("java", "-jar", "server.jar"), root, token, spawner,
                () -> stopped.add("panel"), line -> { });

        try {
            assertTrue(outcome.success(), outcome.message());
            assertEquals(List.of("panel"), stopped, "the port is released exactly once, before the spawn");
            assertEquals(successor.pid(), outcome.successorPid());
            assertTrue(HotUpdate.readyHolds(root.resolve("runtime").resolve(HotUpdate.READY_FILE), token));
        } finally {
            successor.destroyForcibly();
        }
    }

    @Test
    void aSuccessorThatDiesIsReportedInsteadOfLeavingThePanelDown(@TempDir Path root) throws Exception {
        Process dying = javaSleep(1L);
        dying.waitFor();
        List<String> stopped = new ArrayList<>();

        HotUpdate.Outcome outcome = HotUpdate.takeOver(List.of("java", "-jar", "server.jar"), root,
                UUID.randomUUID().toString(), (command, directory, token) -> dying, () -> stopped.add("panel"),
                line -> { });

        assertFalse(outcome.success());
        assertTrue(outcome.message().contains("before it took over"), outcome.message());
        assertEquals(List.of("panel"), stopped, "the caller is told the port was released so it can take it back");
    }

    @Test
    void aReadyFileFromAnotherHandoverIsNotMistaken(@TempDir Path root) throws Exception {
        Path ready = root.resolve("runtime").resolve(HotUpdate.READY_FILE);
        Files.createDirectories(ready.getParent());
        Files.writeString(ready, "a different handover");

        assertFalse(HotUpdate.readyHolds(ready, "this handover"));
        assertEquals("", HotUpdate.runningDigest() == null ? "not null" : "",
                "asking for the digest of a running jar must never fail, only answer");
    }

    @Test
    void onThisHostWeAreNotAContainersInit() {
        // Windows has no /proc, and a Linux container with an init of its own is not us either: in both cases
        // the answer is "you may leave", and the check must never throw its way to an answer.
        assertFalse(HotUpdate.weAreContainerInit());
    }
}