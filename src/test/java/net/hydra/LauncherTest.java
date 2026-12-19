package net.hydra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.hydra.core.Core;
import net.hydra.core.CoreConfig;
import net.hydra.core.Instance;
import net.hydra.core.InstanceStore;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the operator sees in the hosting panel's console when the core starts. This is the only
 * channel we have before the panel is configured, so a warning that does not appear here does
 * not exist.
 */
class LauncherTest {

    /** No detection in a test: asking the internet what our address is, is not a unit test's job. */
    private static final Launcher.AddressResolver NO_ADDRESS = (configured, environment) -> "";

    @Test
    void theBannerNamesTheEnvironmentTheHostGaveUs(@TempDir Path dir) throws Exception {
        Launcher.Boot boot = Launcher.boot(Map.of("SERVER_PORT", "25600", "SERVER_MEMORY", "4096"), dir,
                (configured, environment) -> "203.0.113.9");
        try {
            String banner = String.join("\n", boot.banner());

            assertTrue(banner.contains("25600"), banner);
            assertTrue(banner.contains("4096 MB"), banner);
            assertTrue(banner.contains("panel          : http://203.0.113.9:8080/"),
                    "an operator needs an address they can paste, not the address the core binds: " + banner);
            assertTrue(banner.contains("bind           : "), banner);
        } finally {
            boot.close();
        }
    }

    @Test
    void anAddressThatCannotBeFoundIsSaidRatherThanFaked(@TempDir Path dir) throws Exception {
        Launcher.Boot boot = Launcher.boot(Map.of(), dir, (configured, environment) -> "");
        try {
            String banner = String.join("\n", boot.banner());

            assertTrue(banner.contains("panel          : port 8080"), banner);
            assertTrue(banner.contains("publicAddress"), "and it names the setting that pins it: " + banner);
        } finally {
            boot.close();
        }
    }

    @Test
    void theFirstBootWritesTheConfigurationItDecidedOn(@TempDir Path dir) throws Exception {
        Launcher.Boot boot = Launcher.boot(Map.of("SERVER_PORT", "25600"), dir, (configured, environment) -> "");
        String password;
        try {
            String banner = String.join("\n", boot.banner());
            password = banner.lines().filter(line -> line.contains("owner password"))
                    .map(line -> line.substring(line.indexOf(':') + 1).trim()).findFirst().orElseThrow();
            assertTrue(banner.contains("wrote " + CoreConfig.CONFIG_FILE_NAME), banner);
            assertTrue(banner.contains("not printed again"),
                    "the one password the console shows has to say that it is the only time: " + banner);
            assertFalse(banner.contains("api keys"),
                    "a console ends up in screenshots, so it does not advertise what credentials exist: " + banner);
        } finally {
            boot.close();
        }

        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        assertTrue(Files.isRegularFile(file), "the panel should remember what it decided, not say it once");
        CoreConfig written = CoreConfig.load(file, Map.of());
        assertEquals("admin", written.owner().username());
        assertEquals(password, written.owner().password(),
                "including the generated password, so it is not only in a log");
        assertEquals(25600, written.primaryPort(), "and the port the host gave us");
    }

    @Test
    void aBootAfterTheConfigurationExistsDoesNotRewriteIt(@TempDir Path dir) throws Exception {
        Launcher.Boot first = Launcher.boot(Map.of(), dir, (configured, environment) -> "");
        first.close();
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        String before = Files.readString(file);

        Launcher.Boot second = Launcher.boot(Map.of(), dir, (configured, environment) -> "");
        try {
            String banner = String.join("\n", second.banner());
            assertFalse(banner.contains("wrote " + CoreConfig.CONFIG_FILE_NAME),
                    "a file that exists is the operator's, and is not ours to rewrite on every boot");
            assertFalse(banner.contains("owner password"),
                    "the password is printed on the boot that generated it, and never again: " + banner);
        } finally {
            second.close();
        }
        assertEquals(before, Files.readString(file));
    }

    /**
     * The old orchestrator's config.json is not read at all.
     *
     * <p>It is a different program's file: its accounts lived in its own database and its settings meant
     * different things. The panel reads hydra-config.json and nothing else, so a volume with an old file in it
     * boots exactly like an empty one.
     */
    @Test
    void thePreviousCoresConfigFileIsNotRead(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.json"),
                "{\"listenPort\":20040,\"adminUser\":\"admin\",\"adminPass\":\"admin\"}");

        Launcher.Boot boot = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        try {
            String banner = String.join("\n", boot.banner());

            assertFalse(banner.contains("previous"), "nothing is taken over from the old file: " + banner);
            assertTrue(banner.contains("panel          : port 8080"), banner);
            assertTrue(banner.contains("owner password : "), "a fresh account is created instead: " + banner);
            assertTrue(Files.isRegularFile(dir.resolve(CoreConfig.CONFIG_FILE_NAME)), banner);
        } finally {
            boot.close();
        }
    }

    /**
     * A configuration file that went missing is created again on the next boot, even with accounts in place.
     *
     * <p>Deleting hydra-config.json must not leave the panel without one for ever: it is written back with the
     * settings in use. The password is not in it, because only its hash is kept in runtime/users.json - and the
     * account keeps working with the password it was given.
     */
    @Test
    void aMissingConfigurationFileIsWrittenAgainEvenWhenAccountsExist(@TempDir Path dir) throws Exception {
        Launcher.Boot first = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        String password;
        try {
            String banner = String.join("\n", first.banner());
            password = banner.lines().filter(line -> line.contains("owner password"))
                    .map(line -> line.substring(line.indexOf(':') + 1).trim()).findFirst().orElseThrow();
        } finally {
            first.close();
        }
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        assertTrue(Files.deleteIfExists(file));

        Launcher.Boot second = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        try {
            String banner = String.join("\n", second.banner());
            assertTrue(Files.isRegularFile(file), "the configuration file is created again");
            assertTrue(banner.contains("wrote " + CoreConfig.CONFIG_FILE_NAME), banner);
            assertFalse(banner.contains("owner password"), "the account exists, nothing new to print: " + banner);
            assertTrue(banner.contains("owner          : admin (account in runtime/users.json"), banner);
            CoreConfig written = CoreConfig.load(file, Map.of());
            assertFalse(written.owner().isConfigured(),
                    "the file does not pretend to hold a password it cannot know");
            UserStore users = new UserStore(dir.resolve("runtime").resolve("users.json"));
            assertTrue(users.verifyCredentials("admin", password),
                    "and the account still signs in with the password it was given");
        } finally {
            second.close();
        }
    }

    @Test
    void aFreshInstallPrintsAnOwnerPasswordThatActuallyWorks(@TempDir Path dir) throws Exception {
        Launcher.Boot boot = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        try {
            String banner = String.join("\n", boot.banner());
            String password = banner.lines()
                    .filter(line -> line.contains("owner password"))
                    .map(line -> line.substring(line.indexOf(':') + 1).trim())
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no password was printed:\n" + banner));

            UserStore users = new UserStore(dir.resolve("runtime").resolve("users.json"));
            assertTrue(users.verifyCredentials("admin", password),
                    "the password printed to the console must be the one that signs in");
        } finally {
            boot.close();
        }
    }

    @Test
    void theOwnerNamedInTheConfigurationIsTheOneThatWorks(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(CoreConfig.CONFIG_FILE_NAME);
        CoreConfig.load(file, Map.of())
                .withOwner(new CoreConfig.Owner("operator", "a password from the config"))
                .save(file);

        Launcher.Boot boot = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        try {
            assertTrue(String.join("\n", boot.banner()).contains("owner          : operator"));
            UserStore users = new UserStore(dir.resolve("runtime").resolve("users.json"));
            assertTrue(users.verifyCredentials("operator", "a password from the config"));
            assertTrue(users.byUsername("operator").orElseThrow().owner());
        } finally {
            boot.close();
        }
    }

    @Test
    void aDamagedStateFileIsReportedInsteadOfHidden(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("runtime"));
        Files.writeString(dir.resolve("runtime").resolve("state.json"), "{ broken");
        try {
            Launcher.Boot boot = Launcher.boot(Map.of(), dir, NO_ADDRESS);
            try {
                assertTrue(String.join("\n", boot.banner()).contains("WARNING"),
                        "the operator has to learn that servers were dropped");
            } finally {
                boot.close();
            }
        } catch (IOException e) {
            throw new AssertionError("boot should not fail on a damaged state file", e);
        } catch (net.hydra.core.CoreException e) {
            throw new AssertionError("boot should not fail on a damaged state file", e);
        }
    }

    @Test
    void autostartFailuresAreCollectedInsteadOfStoppingTheBoot(@TempDir Path dir) throws Exception {
        // An autostart server without a jar: it must be reported, and the core must still boot.
        new InstanceStore(dir.resolve("runtime").resolve("state.json"))
                .put(Instance.server("survival", 25566).withAutostart(true));

        Launcher.Boot boot = Launcher.boot(Map.of("SERVER_PORT", "25600"), dir, NO_ADDRESS);
        try {
            assertEquals(1, boot.failures().size());
            assertTrue(boot.failures().get(0).contains("survival"), boot.failures().toString());
        } finally {
            boot.close();
        }
    }

    /**
     * An install that the container killed is reported on the next boot.
     *
     * <p>The progress of an install lives in the panel's memory and dies with the process, so a container
     * killed mid-install leaves a server with no jar and no reason anywhere; the note the install leaves in the
     * server's directory is what turns that silence into a line an operator can act on.
     */
    @Test
    void anInstallThatNeverFinishedIsReportedOnTheNextBoot(@TempDir Path dir) throws Exception {
        new InstanceStore(dir.resolve("runtime").resolve("state.json"))
                .put(Instance.server("survival", 25566));
        Files.createDirectories(dir.resolve("instances").resolve("survival"));
        net.hydra.core.Installs.started(dir.resolve("instances").resolve("survival"), "Vanilla 26.4");

        Launcher.Boot boot = Launcher.boot(Map.of("SERVER_PORT", "25600"), dir, NO_ADDRESS);
        try {
            assertEquals(1, boot.interruptedInstalls().size(), boot.interruptedInstalls().toString());
            String note = boot.interruptedInstalls().get(0);
            assertTrue(note.contains("Vanilla 26.4"), note);
            assertTrue(note.contains("survival"), note);
        } finally {
            boot.close();
        }
    }

    @Test
    void theChildJvmIsTheOneWeAreRunningOn(@TempDir Path dir) throws Exception {
        Launcher.Boot boot = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        try {
            assertTrue(Files.isExecutable(boot.javaExecutable()),
                    "the host gave us a JVM; children must use it rather than downloading one: "
                            + boot.javaExecutable());
        } finally {
            boot.close();
        }
    }

    /**
     * The host's stop command, off this process's own standard input.
     *
     * <p>That is how a Pterodactyl egg stops a server whose stop is {@code {"type":"command","value":"stop"}}:
     * the daemon writes the line to the server's stdin and waits for the process to end. This core *is* that
     * process, so a core that never reads stdin cannot be stopped - Wings then holds its power lock for ten
     * minutes and SIGKILLs the container, and every attempt after that is refused with "another power action
     * is currently being processed".
     */
    @Test
    void theHostsStopCommandOnStdinStopsTheCoreAndEnds() throws Exception {
        List<String> calls = new java.util.ArrayList<>();
        java.io.BufferedReader input = new java.io.BufferedReader(new java.io.StringReader("noise\nstop\n"));

        Launcher.watchForStopCommand(input, () -> calls.add("shutdown"), () -> calls.add("exit"));

        assertEquals(List.of("shutdown", "exit"), calls);
    }

    @Test
    void aLineThatIsNotTheStopCommandDoesNotEndTheCore() throws Exception {
        List<String> calls = new java.util.ArrayList<>();
        java.io.BufferedReader input = new java.io.BufferedReader(new java.io.StringReader("say hi\nlist\n"));

        Launcher.watchForStopCommand(input, () -> calls.add("shutdown"), () -> calls.add("exit"));

        assertEquals(List.of(), calls, "an ordinary console line must not end the core");
    }

    @Test
    void aStopWhoseShutdownFailsIsStillEnded() throws Exception {
        List<String> calls = new java.util.ArrayList<>();
        java.io.BufferedReader input = new java.io.BufferedReader(new java.io.StringReader("stop\n"));

        assertThrows(IllegalStateException.class, () -> Launcher.watchForStopCommand(input,
                () -> {
                    throw new IllegalStateException("the panel refused to close");
                },
                () -> calls.add("exit")));

        assertEquals(List.of("exit"), calls, "an operator who asked for a stop has to get one");
    }

    /**
     * An operator who updates twice in a row is told where the console is, and what to do when it is not there.
     *
     * <p>The process that reads the hosting console is the one the container started, so an update leaves an older
     * core holding it - a live deployment typed `update` after an update, was answered "the commands go to the core
     * that runs them now", and had no way to know that one restart of the container is all it takes.
     */
    @Test
    void aCoreThatTookThePanelOverSaysWhereTheConsoleIs() {
        String hint = String.join("\n", Launcher.consoleHandoverHint());

        assertTrue(hint.contains("older than this build"), hint);
        assertTrue(hint.contains("restart the container once"), hint);
    }

    /**
     * Two updates at the same moment are not two updates.
     *
     * <p>An automatic check and an operator typing `update` want the same thing at the same instant on any container
     * where automatic updating is on, because a core that has just taken the panel over checks immediately. Two of
     * them used to race for the same release file: one handed over and the other said "the release could not be
     * downloaded ... nothing was changed", which was false. One runs, the other is told so.
     */
    @Test
    void aSecondUpdateIsRefusedWhileOneIsUnderWay() throws Exception {
        assertTrue(Launcher.beginUpdate());
        try {
            java.util.concurrent.atomic.AtomicBoolean second = new java.util.concurrent.atomic.AtomicBoolean(true);
            Thread other = new Thread(() -> second.set(Launcher.beginUpdate()), "second-update");
            other.start();
            other.join();

            assertFalse(second.get(), "a second update on another thread must not even start");
        } finally {
            Launcher.endUpdate();
        }
        assertTrue(Launcher.beginUpdate(), "and the right is free again once the first is done");
        Launcher.endUpdate();
    }

    @Test
    void theVersionIsNotEmpty() {
        assertTrue(Launcher.VERSION.matches("\\d+\\.\\d+\\.\\d+"), Launcher.VERSION);
        assertTrue(!Launcher.NAME.isBlank());
    }

    /**
     * A stop the host asked for is not cut off by the panel closing underneath it.
     *
     * <p>The JVM ends when its last non-daemon thread does, and the panel's threads are the ones that hold it: the
     * stop word closes the panel first, so the process was free to exit in the middle of asking the servers to
     * stop - and a live deployment saw exactly that, the core printing "stopping every server, then ending" and
     * ending the same second while every server was killed with the container. This runs that sequence in a real
     * second JVM, because what is under test is when that JVM is allowed to end.
     */
    @Test
    void aStopTheHostAskedForIsNotCutOffByThePanelClosing(@TempDir Path dir) throws Exception {
        Path marker = dir.resolve("shutdown.txt");
        Process probe = new ProcessBuilder(Launcher.javaExecutable().toString(), "-cp",
                System.getProperty("java.class.path"), StopGuardProbe.class.getName(), marker.toString())
                .redirectErrorStream(true)
                .start();
        assertTrue(probe.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "the probe did not end");

        String written = Files.readString(marker);
        assertTrue(written.contains("stopped"),
                "the shutdown was cut off before it had finished: " + written.replace("\n", " | "));
    }

    @Test
    void aSecondBootOfTheSameRootSeesTheSameServers(@TempDir Path dir) throws Exception {
        Core first = Core.withJavaExecutable(dir, net.hydra.core.CoreConfig.load(
                dir.resolve("hydra-config.json"), Map.of()), Launcher.javaExecutable());
        first.create(Instance.server("survival", 25566));
        first.close();

        Launcher.Boot boot = Launcher.boot(Map.of(), dir, NO_ADDRESS);
        try {
            assertEquals(List.of("survival"), boot.core().instances().stream().map(Instance::id).toList());
        } finally {
            boot.close();
        }
    }
}