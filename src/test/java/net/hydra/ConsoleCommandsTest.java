package net.hydra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.hydra.panel.PanelServlet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What an operator can type on this core's own console, besides the words that stop it.
 *
 * <p>{@code update} asks the core to bring itself up to date and hand the panel over to the new one;
 * {@code autoupdate on} and {@code autoupdate off} decide whether that happens at every start. Both are typed in
 * the hosting panel's console, which is where an operator is when they need them, so both have to answer there
 * rather than silently do nothing.
 *
 * <p>What is asserted here is the decision, not the handover: a handover starts a JVM, and the releases used in
 * these tests are deliberately unavailable, so the core has to refuse to change anything.
 */
class ConsoleCommandsTest {

    /** A release from the future that cannot be downloaded, so nothing in these tests ever replaces a core. */
    private static final String UNREACHABLE_RELEASE = "{\"tag_name\":\"v9.9.9\",\"assets\":[{"
            + "\"name\":\"hydra-core-9.9.9.jar\",\"browser_download_url\":\"https://example.invalid/hydra.jar\","
            + "\"size\":10}]}";

    /** An old release, so there is nothing to update to. */
    private static final String OLD_RELEASE = "{\"tag_name\":\"v0.9.0\",\"assets\":[{"
            + "\"name\":\"hydra-core-0.9.0.jar\",\"browser_download_url\":\"https://example.invalid/old.jar\","
            + "\"size\":10}]}";

    private net.hydra.core.Updates check(Path dir, String current, String answer) {
        return new net.hydra.core.Updates("someone/hydra", current, dir, url -> answer);
    }

    /** A handover that records being asked and never replaces anything. */
    private static final class RecordingHandover implements PanelServlet.CoreUpdater {
        private final AtomicInteger asked = new AtomicInteger();

        @Override
        public PanelServlet.Refusal refuse(String file) {
            asked.incrementAndGet();
            return new PanelServlet.Refusal(409, "ConflictHttpException", "not in this test");
        }

        @Override
        public net.hydra.core.HotUpdate.Outcome update(String file, java.util.function.Consumer<String> log) {
            return new net.hydra.core.HotUpdate.Outcome(false, "not in this test", 0L);
        }
    }

    private List<String> said = new ArrayList<>();

    @Test
    void updatingWhenThereIsNothingNewerChangesNothing(@TempDir Path dir) {
        RecordingHandover handover = new RecordingHandover();

        boolean updated = Launcher.updateNow(check(dir, "1.0.0", OLD_RELEASE), dir, handover, said::add);

        assertFalse(updated);
        assertEquals(0, handover.asked.get(), "nothing was handed over");
        assertTrue(said.stream().anyMatch(line -> line.contains("the newest release")), said.toString());
    }

    @Test
    void aCheckThatCannotAnswerChangesNothing(@TempDir Path dir) {
        RecordingHandover handover = new RecordingHandover();
        net.hydra.core.Updates failing = new net.hydra.core.Updates("someone/hydra", "1.0.0", dir, url -> {
            throw new java.io.IOException("GitHub could not be reached");
        });

        boolean updated = Launcher.updateNow(failing, dir, handover, said::add);

        assertFalse(updated);
        assertEquals(0, handover.asked.get(), "nothing was handed over");
        assertTrue(said.stream().anyMatch(line -> line.contains("did not answer")), said.toString());
    }

    @Test
    void aReleaseThatCannotBeDownloadedChangesNothing(@TempDir Path dir) {
        RecordingHandover handover = new RecordingHandover();

        boolean updated = Launcher.updateNow(check(dir, "1.0.0", UNREACHABLE_RELEASE), dir, handover, said::add);

        assertFalse(updated);
        assertEquals(0, handover.asked.get(), "the core was never handed over to something undownloadable");
        assertTrue(said.stream().anyMatch(line -> line.contains("could not be downloaded")), said.toString());
    }

    /**
     * A check that answered before the release existed does not get to answer `update`.
     *
     * <p>The first answer here is an older release, the way a core that started days ago holds the answer from its
     * start; the second is what GitHub says now. A real deployment reported "nothing to update to" for a release
     * that had been published since, because the answer from startup was used as it was.
     */
    @Test
    void updatingAsksAgainEvenWhenAnEarlierAnswerWasFine(@TempDir Path dir) {
        AtomicInteger fetches = new AtomicInteger();
        net.hydra.core.Updates check = new net.hydra.core.Updates("someone/hydra", "1.0.0", dir, url -> {
            return fetches.incrementAndGet() == 1 ? OLD_RELEASE : "{\"tag_name\":\"v1.0.9\",\"assets\":[{"
                    + "\"name\":\"hydra-core-1.0.9.jar\",\"browser_download_url\":\"https://example.invalid/new.jar\","
                    + "\"size\":10}]}";
        });
        check.checkNow();
        assertTrue(check.latest().orElseThrow().version().startsWith("0"), "the first answer was the old release");

        Launcher.updateNow(check, dir, new RecordingHandover(), said::add);

        assertEquals(2, fetches.get(), "a second question is what makes `update` an update");
        assertTrue(said.stream().anyMatch(line -> line.contains("v1.0.9 is published")), said.toString());
    }
    @Test
    void theConsoleCommandUpdateIsWhatReachesTheUpdater(@TempDir Path dir) throws Exception {
        AtomicInteger consulted = new AtomicInteger();
        net.hydra.core.Updates nothingNewer = check(dir, "1.0.0", OLD_RELEASE);

        Launcher.handleConsoleCommand("update", dir,
                () -> {
                    consulted.incrementAndGet();
                    return nothingNewer;
                },
                RecordingHandover::new);

        // The command runs on its own thread so that the console keeps answering while it works.
        for (int i = 0; i < 50 && consulted.get() == 0; i++) {
            Thread.sleep(100);
        }
        assertEquals(1, consulted.get(), "`update` asks the update check, in the hosting panel's console");
    }

    @Test
    void aCommandThatIsNotUpdateAsksNothing(@TempDir Path dir) throws Exception {
        AtomicInteger consulted = new AtomicInteger();

        Launcher.handleConsoleCommand("wibble", dir, () -> {
            consulted.incrementAndGet();
            return check(dir, "1.0.0", OLD_RELEASE);
        }, RecordingHandover::new);

        Thread.sleep(300);
        assertEquals(0, consulted.get());
    }

    @Test
    void autoupdateIsWrittenDownAndReportedWhereItWasTyped(@TempDir Path dir) throws Exception {
        new net.hydra.core.CoreConfig("0.0.0.0", 8080, 25565, 0, List.of(), "", "")
                .save(dir.resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME));
        assertFalse(Launcher.autoUpdateEnabled(dir, Map.of()), "off until it is asked for");

        Launcher.handleConsoleCommand("autoupdate on", dir, () -> null, RecordingHandover::new);

        assertTrue(Launcher.autoUpdateEnabled(dir, Map.of()), "the next start updates itself");
        assertTrue(net.hydra.core.CoreConfig
                .load(dir.resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME), Map.of()).autoUpdate());

        Launcher.handleConsoleCommand("autoupdate off", dir, () -> null, RecordingHandover::new);

        assertFalse(Launcher.autoUpdateEnabled(dir, Map.of()));
    }

    @Test
    void theConsoleStillEndsTheCoreOnAStopWord(@TempDir Path dir) throws Exception {
        List<String> calls = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        BufferedReader input = new BufferedReader(new StringReader("update\nstop\n"));

        Launcher.watchForStopCommand(input, () -> calls.add("shutdown"), () -> calls.add("exit"), commands::add);

        assertEquals(List.of("shutdown", "exit"), calls, "a stop word still ends the core");
        assertEquals(List.of("update"), commands, "and everything else goes to the command handler");
    }

    /**
     * After a handover the host's console belongs to the core that runs the servers.
     *
     * <p>This core becomes a keeper that owns the container's standard input, and the successor it started got a
     * pipe of its own that nothing would ever write to. So a live deployment typed `update` after an update and
     * was told the commands "go to the core that runs them now" - with no way to reach that core short of
     * restarting the container, which stops every server.
     */
    @Test
    void afterAHandoverTheConsoleGoesToTheCoreThatRunsTheServers(@TempDir Path dir) throws Exception {
        // A stand-in for the core that took the panel over: it answers what arrives on its own standard input.
        Process successor = new ProcessBuilder(javaExecutable(), "-cp", System.getProperty("java.class.path"),
                net.hydra.testing.TestProcess.class.getName(), "echo")
                .redirectErrorStream(true)
                .start();
        try (BufferedReader fromSuccessor = new BufferedReader(
                new java.io.InputStreamReader(successor.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
            assertEquals("READY", fromSuccessor.readLine());

            Launcher.Successor handedOver = new Launcher.Successor();
            handedOver.tookOver(successor);
            List<String> calls = new ArrayList<>();
            List<String> commands = new ArrayList<>();

            Launcher.watchForStopCommand(new BufferedReader(new StringReader("update\nstop\n")),
                    () -> calls.add("shutdown"), () -> calls.add("exit"), commands::add, handedOver);

            assertEquals(List.of(), calls, "a keeper must not end itself: the servers are not its to stop");
            assertEquals(List.of(), commands, "nothing is handled here any more");
            assertEquals("GOT update", fromSuccessor.readLine(), "the line goes to the core that runs the servers");
            assertEquals("STOPPING", fromSuccessor.readLine(), "and a stop word reaches it too, not the keeper");
        } finally {
            successor.destroyForcibly();
        }
    }

    /**
     * The keeper ends its container when the core it handed the servers to ends, and says so once.
     *
     * <p>Its only job is to keep the container alive for that core. Left alive with nothing behind it, the host
     * still counts the container as serving while no panel and no server answers.
     */
    @Test
    void theKeeperEndsTheContainerWhenTheCoreThatRunsTheServersEnds(@TempDir Path dir) throws Exception {
        List<String> ended = new ArrayList<>();
        List<String> said = whenTheSuccessorEnds(true, ended);

        assertEquals(List.of("end"), ended, "a container with no core behind it must end");
        assertEquals(List.of("[hydra] the core that took the panel over has ended; this container ends with it"), said,
                "and the console says why it ended");
    }

    /**
     * A keeper that a handover created ends quietly, because the container it lives in is not the one ending.
     *
     * <p>Two updates without a restart leave a keeper watching a keeper. Both used to announce the end of the
     * container, so the console showed the same line twice - and the inner one was announcing an ending while the
     * process the host started was still running.
     */
    @Test
    void aKeeperThatWasItselfAHandoverEndsWithoutClaimingTheContainerEnds(@TempDir Path dir) throws Exception {
        List<String> ended = new ArrayList<>();
        List<String> said = whenTheSuccessorEnds(false, ended);

        assertEquals(List.of("end"), ended, "it still gets out of the way");
        assertEquals(List.of(), said, "but the container is not its to announce: " + said);
    }

    /** Runs the watcher over a real child process and returns what it wrote, up to the moment it ended. */
    private static List<String> whenTheSuccessorEnds(boolean containerInit, List<String> ended) throws Exception {
        Process successor = new ProcessBuilder(javaExecutable(), "-cp", System.getProperty("java.class.path"),
                net.hydra.testing.TestProcess.class.getName(), "sleep", "60000")
                .redirectErrorStream(true)
                .start();
        java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        try {
            Launcher.endWhenSuccessorEnds(successor, containerInit, () -> ended.add("end"),
                    new java.io.PrintStream(said, true, java.nio.charset.StandardCharsets.UTF_8));
            successor.destroyForcibly();
            for (int i = 0; i < 100 && ended.isEmpty(); i++) {
                Thread.sleep(100);
            }
        } finally {
            successor.destroyForcibly();
        }
        return said.toString(java.nio.charset.StandardCharsets.UTF_8).lines()
                .filter(line -> !line.isBlank()).toList();
    }

    private static String javaExecutable() {
        return System.getProperty("java.home") + (System.getProperty("os.name").toLowerCase().contains("win")
                ? "\\bin\\java.exe" : "/bin/java");
    }
}