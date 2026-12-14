package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import net.hydra.testing.TestProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The supervisor is the only thing keeping a fan-out of servers from turning into a fan-out of
 * orphans. These tests start real processes: a fake server, a fake server that spawns a child,
 * and a fake server that exits with a code. Anything mocked here would prove nothing about
 * what the operating system actually does.
 */
class SubprocessRuntimeTest {

    private static final Path JAVA = Path.of(System.getProperty("java.home")).resolve("bin")
            .resolve(System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");

    /** The fake server, launched the way the real one is: a java class with the test classpath. */
    private static List<String> fakeServer(String mode, String argument) {
        return List.of(JAVA.toString(), "-cp", System.getProperty("java.class.path"),
                TestProcess.class.getName(), mode, argument);
    }

    private static SubprocessRuntime runtime(Instance instance, Path dir, List<String> command) {
        return new SubprocessRuntime(instance, dir, () -> command);
    }

    private static void awaitConsole(SubprocessRuntime runtime, String expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (runtime.console().tail(200).contains(expected)) {
                return;
            }
            Thread.sleep(20);
        }
        fail("expected console line <" + expected + "> within 10s; tail was " + runtime.console().tail(200));
    }

    private static String awaitChildPid(SubprocessRuntime runtime) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            for (String line : runtime.console().tail(200)) {
                if (line.startsWith("CHILD ")) {
                    return line.substring("CHILD ".length()).trim();
                }
            }
            Thread.sleep(20);
        }
        fail("the helper never reported a child pid; tail was " + runtime.console().tail(200));
        return "";
    }

    private static boolean pidAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Test
    void startSpawnsTheProcessAndReportsRunning(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("sleep", "60000"))) {
            assertEquals(ServerState.OFFLINE, runtime.state());
            assertEquals(-1, runtime.pid());
            assertEquals(0, runtime.startedAtMillis(), "a server that never started has no uptime");

            runtime.start();

            assertEquals(ServerState.RUNNING, runtime.state());
            assertTrue(runtime.pid() > 0);
            assertTrue(runtime.isAlive());
            assertTrue(runtime.startedAtMillis() > 0, "uptime has to be measurable from a real start time");
            awaitConsole(runtime, "READY");
        }
    }

    @Test
    void consoleOutputBecomesAvailableToReaders(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("sleep", "60000"))) {
            runtime.start();
            awaitConsole(runtime, "READY");

            assertEquals(List.of("READY"), runtime.console().tail(10));
        }
    }

    @Test
    void aCommandIsWrittenToTheServersStdin(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("echo", ""))) {
            runtime.start();
            awaitConsole(runtime, "READY");

            runtime.command("say hello");
            awaitConsole(runtime, "GOT say hello");

            runtime.command("list");
            awaitConsole(runtime, "GOT list");
        }
    }

    @Test
    void stopSendsTheStopCommandAndTheServerLeavesOffline(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("echo", ""))) {
            runtime.start();
            awaitConsole(runtime, "READY");

            runtime.stop(Duration.ofSeconds(10));

            awaitConsole(runtime, "STOPPING");
            assertEquals(ServerState.OFFLINE, runtime.state());
            assertEquals(Optional.of(0), runtime.exitCode());
            assertEquals(-1, runtime.pid());
        }
    }

    @Test
    void twoThreadsSendingCommandsAtOnceNeverMergeTwoLinesIntoOne(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("echo", ""))) {
            runtime.start();
            awaitConsole(runtime, "READY");

            int perThread = 50;
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> senders = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                final String prefix = t == 0 ? "alpha" : "beta";
                Thread sender = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            runtime.command(prefix + "-" + i);
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                senders.add(sender);
                sender.start();
            }
            start.countDown();
            for (Thread sender : senders) {
                sender.join();
            }
            awaitConsole(runtime, "GOT alpha-49");
            awaitConsole(runtime, "GOT beta-49");

            List<String> echoed = runtime.console().tail(500).stream().filter(l -> l.startsWith("GOT ")).toList();
            assertEquals(2 * perThread, echoed.size(), "every command must be echoed exactly once: " + echoed.size());
        }
    }

    /**
     * The state follows the process, not the pipe.
     *
     * <p>Ending a run used to be decided by reading the child's output to its end, so anything else holding
     * that pipe - a grandchild that inherited it, a wrapper script, a launcher that execs the real server - 
     * kept the panel calling the server `stopping` long after the process was gone, and a start was refused
     * because the state still claimed it was there. The grandchild here outlives its parent by far, so the
     * pipe stays open for the whole test.
     */
    @Test
    void theStateFollowsTheProcessEvenWhenSomethingElseHoldsThePipe(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        SubprocessRuntime runtime = runtime(instance, dir, fakeServer("spawn-inherit", "60000"));
        long grandchild = -1;
        try {
            runtime.start();
            grandchild = Long.parseLong(awaitChildPid(runtime));
            assertTrue(pidAlive(grandchild), "the grandchild must be alive for this test to mean anything");

            long deadline = System.currentTimeMillis() + 5_000;
            while (System.currentTimeMillis() < deadline && runtime.state() != ServerState.OFFLINE) {
                Thread.sleep(20);
            }

            assertEquals(ServerState.OFFLINE, runtime.state(),
                    "a server whose process is gone is offline, whatever else still holds its output");
            assertTrue(PidFile.read(dir).isEmpty(), "and its pid file goes with the process");
            assertTrue(pidAlive(grandchild), "the grandchild is still holding the pipe, which is the point");
        } finally {
            if (grandchild > 0) {
                ProcessHandle.of(grandchild).ifPresent(ProcessHandle::destroyForcibly);
            }
            runtime.close();
        }
    }

    @Test
    void killTakesTheWholeProcessTreeAndNotJustTheDirectChild(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("spawn", "60000"))) {
            runtime.start();
            String childPid = awaitChildPid(runtime);
            assertTrue(pidAlive(Long.parseLong(childPid)), "the helper must have a live child before we test killing it");

            runtime.kill();

            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && pidAlive(Long.parseLong(childPid))) {
                Thread.sleep(20);
            }
            assertFalse(pidAlive(Long.parseLong(childPid)),
                    "a server's child processes must not outlive the server itself");
            assertEquals(ServerState.OFFLINE, runtime.state());
        }
    }

    @Test
    void aProcessThatExitsOnItsOwnIsReportedOfflineWithItsExitCode(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("fail", "3"))) {
            runtime.start();

            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && runtime.state() != ServerState.OFFLINE) {
                Thread.sleep(20);
            }

            assertEquals(ServerState.OFFLINE, runtime.state());
            assertEquals(Optional.of(3), runtime.exitCode());
        }
    }

    @Test
    void aServerCannotBeStartedTwice(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("sleep", "60000"))) {
            runtime.start();
            assertThrows(IllegalStateException.class, runtime::start);
        }
    }

    @Test
    void aFailedStartLeavesTheRuntimeOfflineInsteadOfHalfStarted(@TempDir Path dir) {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, List.of("this-binary-does-not-exist-anywhere"))) {
            assertThrows(IOException.class, runtime::start);

            assertEquals(ServerState.OFFLINE, runtime.state());
            assertEquals(-1, runtime.pid());
            assertEquals(Optional.empty(), runtime.exitCode());
        }
    }

    @Test
    void stoppingOrKillingAnOfflineServerIsANoOp(@TempDir Path dir) {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("sleep", "60000"))) {
            runtime.stop(Duration.ofSeconds(1));
            runtime.kill();
            assertEquals(ServerState.OFFLINE, runtime.state());
        }
    }

    @Test
    void stateListenersSeeEveryTransitionExactlyOnce(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        CopyOnWriteArrayList<ServerState> seen = new CopyOnWriteArrayList<>();
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("echo", ""))) {
            runtime.addStateListener(seen::add);

            runtime.start();
            awaitConsole(runtime, "READY");
            runtime.stop(Duration.ofSeconds(10));
            awaitConsole(runtime, "STOPPING");

            assertEquals(List.of(ServerState.STARTING, ServerState.RUNNING, ServerState.STOPPING,
                    ServerState.OFFLINE), seen);
        }
    }

    @Test
    void aFloodOfOutputDoesNotGrowWithoutBoundOrLoseTheNewestLines(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = new SubprocessRuntime(instance, dir,
                () -> fakeServer("flood", "5000"), 100)) {
            runtime.start();
            // The ring only holds 100 lines here, so "READY" is pushed out almost immediately;
            // the count is what tells us every line was read.
            long deadline = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < deadline && runtime.console().totalAppended() < 5001) {
                Thread.sleep(20);
            }

            assertTrue(runtime.console().totalAppended() >= 5001, "every line must have been read");
            assertEquals(100, runtime.console().size(), "the buffer must stay bounded");
            assertEquals("flood-4999", runtime.console().tail(1).get(0), "and keep the newest line");
        }
    }

    @Test
    void writingACommandAfterTheServerDiedFailsLoudlyInsteadOfDisappearing(@TempDir Path dir) throws Exception {
        Instance instance = Instance.server("survival", 25566);
        try (SubprocessRuntime runtime = runtime(instance, dir, fakeServer("fail", "0"))) {
            runtime.start();
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && runtime.state() != ServerState.OFFLINE) {
                Thread.sleep(20);
            }

            assertNotNull(runtime.state());
            assertThrows(IOException.class, () -> runtime.command("say hi"));
        }
    }

    /**
     * Where the JVM comes from is asked when the child starts, because that is the only moment that needs it.
     * Asked any earlier - which is what creating the runtime object used to do - showing a server to somebody
     * (its page, a backup writing a line into its console) would fetch one inside the request drawing it, and
     * answer a browser that had given up long before.
     */
    @Test
    void theJvmIsAskedForWhenTheChildStartsAndNotBefore(@TempDir Path dir) throws Exception {
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        SubprocessRuntime runtime = SubprocessRuntime.of(Instance.server("survival", 25566), dir, () -> {
            asked.incrementAndGet();
            return Path.of("a-jvm-that-is-not-installed-anywhere");
        });

        runtime.state();
        runtime.pid();
        runtime.isAlive();
        runtime.console().append("[hydra] backup started");

        assertEquals(0, asked.get(), "showing a server must cost nothing but a look");

        assertThrows(IOException.class, runtime::start);

        assertEquals(1, asked.get(), "and starting it is the one thing that needs the JVM");
    }
}