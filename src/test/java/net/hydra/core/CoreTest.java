package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.hydra.testing.TestProcess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The composition root: which servers exist, what they are allowed to do, and what happens to
 * them when the operator asks for something impossible.
 *
 * <p>These tests run the real supervisor against a fake server, so a "start" that reports
 * success and does not actually start anything fails here.
 */
class CoreTest {

    private static final Path JAVA = Path.of(System.getProperty("java.home")).resolve("bin")
            .resolve(System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");

    private Core core;

    @AfterEach
    void closeCore() {
        if (core != null) {
            core.close();
            core = null;
        }
    }

    /** A fake server that prints READY, echoes commands and exits on "stop". */
    private static List<String> fakeCommand() {
        return List.of(JAVA.toString(), "-cp", System.getProperty("java.class.path"),
                TestProcess.class.getName(), "echo", "");
    }

    private static Core core(Path root, CoreConfig config) {
        return new Core(root, config, (instance, dir) -> new SubprocessRuntime(instance, dir, CoreTest::fakeCommand, 500));
    }

    private static Core core(Path root, CoreConfig config, List<String> startOrder) {
        return new Core(root, config, (instance, dir) -> {
            startOrder.add(instance.id());
            return new SubprocessRuntime(instance, dir, CoreTest::fakeCommand, 500);
        });
    }

    private static CoreConfig config() {
        return new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", "");
    }

    private static CoreConfig configWithMemory(int memoryMb) {
        return new CoreConfig("127.0.0.1", 8080, 25565, memoryMb, List.of(), "", "");
    }

    private static void writeJar(Core core, String id) throws IOException {
        Instance instance = core.instances().stream().filter(i -> i.id().equals(id)).findFirst().orElseThrow();
        Files.writeString(core.instanceDirectory(id).resolve(instance.jar()), "not a real jar");
    }

    private static void awaitRunning(Core core, String id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (core.runtime(id).map(r -> r.state().isRunning()).orElse(false)) {
                return;
            }
            Thread.sleep(20);
        }
        fail("server " + id + " did not reach running");
    }

    @Test
    void createPreparesTheDirectoryAndPersistsTheInstance(@TempDir Path dir) throws Exception {
        core = core(dir, config());

        core.create(Instance.server("survival", 25566));

        assertTrue(Files.isRegularFile(core.instanceDirectory("survival").resolve("server.properties")));
        assertTrue(Files.isRegularFile(core.instanceDirectory("survival").resolve("eula.txt")));
        assertTrue(Files.isRegularFile(core.stateFile()), "the instance must survive a restart");
        assertEquals(List.of("survival"), core.instances().stream().map(Instance::id).toList());

        Core reloaded = core(dir, config());
        assertEquals(List.of("survival"), reloaded.instances().stream().map(Instance::id).toList());
    }

    /**
     * The interface prints the command line a server will start with. Building that line must not fetch a
     * JVM: opening the console page on a fresh host used to start a fifty-megabyte download, once per
     * request in flight, because drawing the page resolved the JVM for real.
     */
    @Test
    void showingTheCommandLineDoesNotFetchAJvm(@TempDir Path dir) throws Exception {
        List<String> asked = new ArrayList<>();
        core = new Core(dir, config(),
                (instance, directory) -> new SubprocessRuntime(instance, directory, CoreTest::fakeCommand, 500),
                new Core.JavaResolver() {
                    @Override
                    public Path executableFor(String majorVersion) {
                        asked.add(majorVersion);
                        throw new UnsupportedOperationException("a screen must not fetch a JVM");
                    }

                    @Override
                    public Path existingFor(String majorVersion) {
                        return null;
                    }
                });
        core.create(Instance.server("survival", 25566));

        List<String> line = core.commandLine(core.instances().get(0));

        assertEquals(List.of(), asked, "nothing was fetched to draw a page");
        assertEquals("java", line.get(0), "and the line still says what will run: " + line);
    }

    /**
     * Creating a runtime is what showing a server to an operator does: its page, its console, the line a backup
     * writes into that console, a scheduled action. None of it may fetch a JVM - that belongs to starting the
     * server - or a request that shows a screen waits for fifty megabytes it did not ask for.
     */
    @Test
    void creatingARuntimeDoesNotFetchAJvmEither(@TempDir Path dir) throws Exception {
        List<String> asked = new ArrayList<>();
        core = Core.withJavaResolver(dir, config(), major -> {
            asked.add(major);
            throw new UnsupportedOperationException("showing a server must not fetch a JVM");
        });
        core.create(Instance.server("survival", 25566));

        core.runtimeFor("survival").console().append("[hydra] backup started");

        assertEquals(List.of(), asked, "a console line cost nothing but a console line");
    }

    @Test
    void createRefusesADuplicateId(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));

        CoreException error = assertThrows(CoreException.class, () -> core.create(Instance.server("survival", 25567)));
        assertEquals(CoreException.Kind.CONFLICT, error.kind());
    }

    @Test
    void createRefusesAPortAnotherServerAlreadyUses(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));

        CoreException error = assertThrows(CoreException.class, () -> core.create(Instance.server("lobby", 25566)));
        assertEquals(CoreException.Kind.CONFLICT, error.kind());
        assertTrue(error.getMessage().contains("25566"), "the message must name the port: " + error.getMessage());
    }

    @Test
    void createRefusesThePortTheDaemonsOwnApiListensOn(@TempDir Path dir) {
        core = core(dir, config());

        CoreException error = assertThrows(CoreException.class, () -> core.create(Instance.server("survival", 8080)));
        assertEquals(CoreException.Kind.CONFLICT, error.kind());
        assertTrue(error.getMessage().contains("8080"));
    }

    @Test
    void createRefusesAnUnsafeId(@TempDir Path dir) {
        core = core(dir, config());

        CoreException error = assertThrows(CoreException.class, () -> core.create(Instance.server("../escape", 25566)));
        assertEquals(CoreException.Kind.INVALID, error.kind());
        assertFalse(Files.exists(dir.getParent().resolve("escape")));
    }

    @Test
    void startOnAnUnknownServerIsNotFound(@TempDir Path dir) {
        core = core(dir, config());
        CoreException error = assertThrows(CoreException.class, () -> core.start("nope"));
        assertEquals(CoreException.Kind.NOT_FOUND, error.kind());
    }

    @Test
    void startWithoutAJarIsRefusedWithAnActionableMessage(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));

        CoreException error = assertThrows(CoreException.class, () -> core.start("survival"));
        assertEquals(CoreException.Kind.INVALID, error.kind());
        assertTrue(error.getMessage().contains("server.jar"), "the message must name the missing file: " + error.getMessage());
        assertEquals(ServerState.OFFLINE, core.runtime("survival").map(ServerRuntime::state).orElse(ServerState.OFFLINE));
    }

    @Test
    void startBringsTheServerUpAndStopBringsItDown(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        writeJar(core, "survival");

        core.start("survival");
        awaitRunning(core, "survival");
        assertTrue(core.runtime("survival").orElseThrow().pid() > 0);

        core.stop("survival", Duration.ofSeconds(10));

        assertEquals(ServerState.OFFLINE, core.runtime("survival").orElseThrow().state());
    }

    @Test
    void startingAServerBringsItsSettingsInLineFirst(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        writeJar(core, "survival");
        // A server whose files were last written by something else: the port it listens on is not the one the
        // panel shows, and RCON - the only channel into it once a core update takes it over - is switched off.
        Files.writeString(core.instanceDirectory("survival").resolve("server.properties"), """
                enable-rcon=false
                server-port=1
                """);

        core.start("survival");
        awaitRunning(core, "survival");
        try {
            ServerProperties props = ServerProperties.read(
                    core.instanceDirectory("survival").resolve("server.properties"));
            assertEquals("25566", props.get("server-port").orElseThrow(),
                    "the server has to listen where the panel says it does");
            assertEquals("true", props.get("enable-rcon").orElseThrow(),
                    "and it has to be writable over RCON, which is what an adopted console has left");
        } finally {
            core.stop("survival", Duration.ofSeconds(10));
        }
    }

    @Test
    void aForgeStyleServerStartsWithItsArgumentsFileAndNeedsNoJar(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        Instance modded = core.create(Instance.server("modded", 25566).withSoftware("forge", "1.20.1"));
        Path libraries = core.instanceDirectory("modded").resolve("libraries/net/minecraftforge/forge/1.20.1-47.4.28");
        Files.createDirectories(libraries);
        Files.writeString(libraries.resolve("win_args.txt"), "-cp something net.minecraftforge.bootstrap.ForgeBootstrap");
        core.update(modded.withLaunch(LaunchMode.ARGS_FILE,
                "libraries/net/minecraftforge/forge/1.20.1-47.4.28/win_args.txt"));

        core.start("modded");

        awaitRunning(core, "modded");
    }

    @Test
    void aForgeStyleServerWhoseArgumentsFileIsGoneIsRefusedWithAReason(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        Instance modded = core.create(Instance.server("modded", 25566).withSoftware("forge", "1.20.1"));
        core.update(modded.withLaunch(LaunchMode.ARGS_FILE, "libraries/net/minecraftforge/forge/x/win_args.txt"));

        CoreException error = assertThrows(CoreException.class, () -> core.start("modded"));

        assertEquals(CoreException.Kind.INVALID, error.kind());
        assertTrue(error.getMessage().contains("arguments file"), error.getMessage());
    }

    @Test
    void aSecondStartWhileRunningIsAConflict(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        writeJar(core, "survival");
        core.start("survival");
        awaitRunning(core, "survival");

        CoreException error = assertThrows(CoreException.class, () -> core.start("survival"));
        assertEquals(CoreException.Kind.CONFLICT, error.kind());
    }

    @Test
    void commandOnAStoppedServerIsAConflict(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));

        CoreException error = assertThrows(CoreException.class, () -> core.command("survival", "say hi"));
        assertEquals(CoreException.Kind.CONFLICT, error.kind());
    }

    @Test
    void destroyStopsRemovesAndDeletesOnlyThatServer(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        core.create(Instance.server("lobby", 25567));
        writeJar(core, "survival");
        writeJar(core, "lobby");
        core.start("survival");
        core.start("lobby");
        awaitRunning(core, "survival");
        awaitRunning(core, "lobby");
        long pid = core.runtime("survival").orElseThrow().pid();

        core.destroy("survival");

        assertFalse(Files.exists(core.instanceDirectory("survival")), "the server's files are gone");
        assertEquals(List.of("lobby"), core.instances().stream().map(Instance::id).toList());
        assertTrue(core.runtime("survival").isEmpty());
        assertTrue(core.runtime("lobby").orElseThrow().state().isRunning(), "the other server is untouched");
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline
                && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            Thread.sleep(20);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "the destroyed server's process must be dead");
    }

    @Test
    void destroyOnAnUnknownServerIsNotFound(@TempDir Path dir) {
        core = core(dir, config());
        CoreException error = assertThrows(CoreException.class, () -> core.destroy("nope"));
        assertEquals(CoreException.Kind.NOT_FOUND, error.kind());
    }

    @Test
    void startAutostartStartsProxiesFirstAndKeepsGoingPastAFailure(@TempDir Path dir) throws Exception {
        List<String> startOrder = new CopyOnWriteArrayList<>();
        core = core(dir, config(), startOrder);
        core.create(Instance.proxy("proxy", 25565).withAutostart(true));
        core.create(Instance.server("lobby", 25566).withAutostart(true));
        core.create(Instance.server("broken", 25567).withAutostart(true));
        core.create(Instance.server("manual", 25568).withAutostart(false));
        writeJar(core, "proxy");
        writeJar(core, "lobby");
        // "broken" deliberately has no jar

        List<String> failures = core.startAutostart();

        assertEquals(List.of("proxy", "lobby"), startOrder, "the proxy comes up before its backends");
        assertEquals(1, failures.size());
        assertTrue(failures.get(0).contains("broken"), "the failure names the server: " + failures);
        assertTrue(core.runtime("manual").isEmpty(), "autostart=false is not started by autostart");
    }

    @Test
    void updateReplacesTheStoredSettingsWithoutTouchingTheFiles(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        Files.writeString(core.instanceDirectory("survival").resolve("world.dat"), "precious");

        core.update(Instance.server("survival", 25566).withMemoryMb(4096));

        assertEquals(1, core.instances().size());
        assertEquals(4096, core.instances().get(0).memoryMb());
        assertTrue(Files.exists(core.instanceDirectory("survival").resolve("world.dat")),
                "changing settings must not touch the server's data");
        assertEquals(4096, core(dir, config()).instances().get(0).memoryMb(), "and it must be persisted");
    }

    @Test
    void updateRewritesThePortTheServerMustListenOn(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));

        core.update(Instance.server("survival", 25570));

        assertEquals("25570", ServerProperties.read(core.instanceDirectory("survival").resolve("server.properties"))
                .get("server-port").orElseThrow(),
                "the panel would otherwise show one port while the server listens on another");
    }

    @Test
    void updateRefusesAPortThatIsTakenOrOurs(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        core.create(Instance.server("lobby", 25567));

        assertEquals(CoreException.Kind.CONFLICT,
                assertThrows(CoreException.class, () -> core.update(Instance.server("survival", 25567))).kind());
        assertEquals(CoreException.Kind.CONFLICT,
                assertThrows(CoreException.class, () -> core.update(Instance.server("survival", 8080))).kind());
        assertEquals(25566, core.instances().stream().filter(i -> i.id().equals("survival")).findFirst()
                .orElseThrow().port(), "a refused update must not change anything");
    }

    @Test
    void updateOnAnUnknownServerIsNotFound(@TempDir Path dir) {
        core = core(dir, config());
        assertEquals(CoreException.Kind.NOT_FOUND,
                assertThrows(CoreException.class, () -> core.update(Instance.server("nope", 25566))).kind());
    }

    @Test
    void changedLaunchSettingsReachTheChildOnTheNextStart(@TempDir Path dir) throws Exception {
        List<Instance> builds = new CopyOnWriteArrayList<>();
        core = new Core(dir, config(), (instance, directory) -> {
            builds.add(instance);
            return new SubprocessRuntime(instance, directory, CoreTest::fakeCommand, 500);
        });
        core.create(Instance.server("survival", 25566).withMemoryMb(1024));
        writeJar(core, "survival");
        core.start("survival");
        awaitRunning(core, "survival");

        core.stop("survival", Duration.ofSeconds(10));
        core.update(Instance.server("survival", 25566).withMemoryMb(4096));
        core.start("survival");
        awaitRunning(core, "survival");

        assertEquals(1024, builds.get(0).memoryMb(), "the first start used the original settings");
        assertEquals(4096, builds.get(1).memoryMb(),
                "the runtime must be rebuilt from the new settings, not reused with the old numbers");
    }

    @Test
    void closeStopsEveryServer(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        core.create(Instance.server("lobby", 25567));
        writeJar(core, "survival");
        writeJar(core, "lobby");
        core.start("survival");
        core.start("lobby");
        awaitRunning(core, "survival");
        awaitRunning(core, "lobby");
        List<Long> pids = new ArrayList<>();
        core.runtime("survival").ifPresent(r -> pids.add(r.pid()));
        core.runtime("lobby").ifPresent(r -> pids.add(r.pid()));

        core.close();

        for (long pid : pids) {
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                Thread.sleep(20);
            }
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                    "closing the core must not leave a server running: pid " + pid);
        }
    }

    /**
     * The window a graceful stop is given has to outlast a save.
     *
     * <p>Measured on a live panel: stopping a server right after it started, its own world save took about
     * fifteen seconds on a tiny world, and a modpack's world is much larger. A thirty-second window - and
     * thirty-five to the SIGKILL after it - can cut a save in half, and a half-written world is damage a
     * hosting panel must not cause. Wings gives a container ten minutes; so do we, and an operator in a hurry
     * has `kill`, which forces the server at once.
     */
    @Test
    void theWindowAGracefulStopIsGivenOutlastsASave() {
        assertTrue(Core.DEFAULT_STOP_GRACE.toMinutes() >= 10,
                "a stop is a request to save and shut down: " + Core.DEFAULT_STOP_GRACE);
    }

    /**
     * Closing the core asks its servers to stop together, not one after another.
     *
     * <p>A save is the long part of a stop, and the width of the host's own window (ten minutes for the
     * container) belongs to all of the servers at once: three servers stopped in turn could take three times
     * as long as the container is allowed to live. Each fake server records when its own save began and ended,
     * so the test asks whether the two intervals overlapped rather than whether the clock was fast enough.
     */
    @Test
    void closingTheCoreStopsItsServersTogetherRatherThanOneAfterAnother(@TempDir Path dir) throws Exception {
        core = new Core(dir, config(), (instance, directory) -> new SubprocessRuntime(instance, directory,
                () -> List.of(JAVA.toString(), "-cp", System.getProperty("java.class.path"),
                        TestProcess.class.getName(), "slow-stop", "1200")));
        core.create(Instance.server("first", 25566));
        core.create(Instance.server("second", 25567));
        writeJar(core, "first");
        writeJar(core, "second");
        core.start("first");
        core.start("second");
        awaitRunning(core, "first");
        awaitRunning(core, "second");

        long begun = System.currentTimeMillis();
        core.close();
        long elapsed = System.currentTimeMillis() - begun;

        long[] first = saveInterval(core.instanceDirectory("first"));
        long[] second = saveInterval(core.instanceDirectory("second"));
        assertTrue(Math.max(first[0], second[0]) < Math.min(first[1], second[1]),
                "the two saves overlapped: " + List.of(first, second));
        assertTrue(elapsed < 2400,
                "two 1.2 s saves together, not one after the other: " + elapsed + " ms");
    }

    /** The begin/end a `slow-stop` fake server wrote for its own save. */
    private static long[] saveInterval(Path directory) throws IOException {
        String[] parts = Files.readString(directory.resolve("stop.times")).trim().split("\\s+");
        return new long[] { Long.parseLong(parts[0]), Long.parseLong(parts[1]) };
    }

    /**
     * Ending the core asks each server to stop; it does not kill them.
     *
     * <p>A Minecraft world that is SIGKILLed mid-write is damage a hosting panel must not cause, and the
     * host's own Stop is meant to be the graceful one. The fake server prints STOPPING when it is asked to
     * stop, so a core that merely killed its children would leave that line out.
     */
    @Test
    void closingTheCoreAsksEveryServerToStopRatherThanKillingIt(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        writeJar(core, "survival");
        core.start("survival");
        awaitRunning(core, "survival");
        ConsoleBuffer console = core.runtime("survival").orElseThrow().console();

        core.close();

        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline
                && console.tail(200).stream().noneMatch(line -> line.contains("STOPPING"))) {
            Thread.sleep(20);
        }
        assertTrue(console.tail(200).stream().anyMatch(line -> line.contains("STOPPING")),
                "the server was asked to stop, not killed: " + console.tail(200));
    }

    @Test
    void aRestartKeepsTheSameConsoleBufferSoTheOperatorDoesNotLoseTheLog(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        writeJar(core, "survival");
        core.start("survival");
        awaitRunning(core, "survival");
        ConsoleBuffer console = core.runtime("survival").orElseThrow().console();

        core.stop("survival", Duration.ofSeconds(10));
        core.start("survival");
        awaitRunning(core, "survival");

        assertSame(console, core.runtime("survival").orElseThrow().console(),
                "a restart must not throw away the log the operator is reading");
    }

    @Test
    void diskBytesReportsTheSizeOfTheServerDirectory(@TempDir Path dir) throws Exception {
        core = core(dir, config());
        core.create(Instance.server("survival", 25566));
        Files.writeString(core.instanceDirectory("survival").resolve("world.dat"), "0123456789");

        assertTrue(core.diskBytes("survival") >= 10);
        assertEquals(0, core.diskBytes("never-created"));
    }

    @Test
    void theMemoryCeilingIsEnforcedWhenAServerActuallyStarts(@TempDir Path dir) throws Exception {
        core = core(dir, configWithMemory(2048));
        core.create(Instance.server("first", 25566).withMemoryMb(1536));
        core.create(Instance.server("second", 25567).withMemoryMb(1536));
        writeJar(core, "first");
        writeJar(core, "second");

        core.start("first");
        awaitRunning(core, "first");

        CoreException error = assertThrows(CoreException.class, () -> core.start("second"));
        assertEquals(CoreException.Kind.CONFLICT, error.kind());
        assertTrue(error.getMessage().contains("3072"), "the message must show the total asked for: " + error.getMessage());
        assertTrue(error.getMessage().contains("2048"), "and the ceiling: " + error.getMessage());
    }

    @Test
    void aStoppedServerStopsCountingAgainstTheCeiling(@TempDir Path dir) throws Exception {
        core = core(dir, configWithMemory(2048));
        core.create(Instance.server("first", 25566).withMemoryMb(1536));
        core.create(Instance.server("second", 25567).withMemoryMb(1536));
        writeJar(core, "first");
        writeJar(core, "second");
        core.start("first");
        awaitRunning(core, "first");

        core.stop("first", Duration.ofSeconds(10));
        core.start("second");

        awaitRunning(core, "second");
    }
}