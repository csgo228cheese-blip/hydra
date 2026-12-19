package net.hydra;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.hydra.core.ActivityLog;
import net.hydra.core.ApiKeys;
import net.hydra.core.Authorizer;
import net.hydra.core.Backups;
import net.hydra.core.Core;
import net.hydra.core.CoreConfig;
import net.hydra.core.CoreException;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.GrantStore;
import net.hydra.core.InviteStore;
import net.hydra.core.Modpacks;
import net.hydra.core.PanelTokens;
import net.hydra.core.PublicAddress;
import net.hydra.core.UserStore;
import net.hydra.core.JavaRuntimes;
import net.hydra.core.Scheduler;
import net.hydra.core.Schedules;
import net.hydra.panel.PanelServer;
import net.hydra.panel.PanelServlet;
import net.hydra.panel.WebAssets;

/**
 * The entry point the hosting egg starts.
 *
 * <p>This class exists because of one fact: the startup command inside the container belongs to the
 * hosting panel, not to us. Whatever the egg says - {@code java -jar server.jar} in the common case
 * - is what runs, so this jar has to be the Minecraft server from the host's point of view, take
 * its port and memory from the environment the host provides, and then keep every real server alive
 * until this process ends.
 *
 * <p>It is also the whole product: one jar that serves the web panel and runs the servers.
 */
public final class Launcher {

    public static final String NAME = "HYDRA Core";
    public static final String VERSION = "1.1.11";

    /**
     * One update at a time.
     *
     * <p>Three of them can be asked for at once - the check at startup, the one an interval runs, and an operator
     * typing `update` in the console - and on a container where automatic updating is on that is the normal case,
     * because a core that has just taken the panel over checks for a newer release immediately. Two of them used
     * to download the same release into the same file and race for it: one handed the panel over and the other
     * reported "the release could not be downloaded ... nothing was changed", which was not true at all. The
     * second one is refused now, by name, before it touches anything. Reentrant, because the console path calls
     * the handover itself, and a quiet refusal is better than two handovers.
     */
    private static final java.util.concurrent.locks.ReentrantLock UPDATE_UNDER_WAY =
            new java.util.concurrent.locks.ReentrantLock();

    /** Takes the right to update, or answers false when something else is in the middle of one. */
    static boolean beginUpdate() {
        return UPDATE_UNDER_WAY.tryLock();
    }

    /** Gives it back. */
    static void endUpdate() {
        UPDATE_UNDER_WAY.unlock();
    }

    /** How long a panel login stays valid. Long enough to be usable, short enough to expire. */
    public static final Duration SESSION_LIFETIME = Duration.ofHours(12);

    private Launcher() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && ("--version".equals(args[0]) || "-v".equals(args[0]))) {
            System.out.println(NAME + " " + VERSION);
            return;
        }
        if (args.length > 0 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.println(NAME + " " + VERSION);
            System.out.println("Run with no arguments inside the hosting container.");
            System.out.println("Configuration comes from the environment the host sets");
            System.out.println("(SERVER_PORT, SERVER_MEMORY) and from " + CoreConfig.CONFIG_FILE_NAME + ".");
            return;
        }

        Path root = Path.of("").toAbsolutePath().normalize();
        // Every line from here on is coloured by what it is, on its way to the console the host shows: an error is
        // red, a warning yellow, something finished green, and this core's own lines are grey so a server's output
        // stands out from them. Installed after the argument handling on purpose: `--version` is read by scripts, and
        // a script is not a terminal.
        System.setOut(net.hydra.core.ColouredConsole.over(System.out));
        String takeover = System.getenv(net.hydra.core.HotUpdate.TAKEOVER_KEY);
        boolean takingOver = startedByHandover();
        // Everything that references the running core is held in one place, so that a core which has handed
        // its servers over can let go of all of it: a keeper then costs a quiet JVM rather than a whole panel.
        java.util.concurrent.atomic.AtomicReference<Boot> bootRef =
                new java.util.concurrent.atomic.AtomicReference<>(boot(System.getenv(), root));
        // One shutdown, whichever asked for it first: the host's stop command on this process's stdin, or a
        // signal. Without the guard a stop command would close everything and then the JVM's own hook would do
        // the same work a second time.
        java.util.concurrent.atomic.AtomicBoolean stopping = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable shutdown = () -> {
            if (!stopping.compareAndSet(false, true)) {
                return;
            }
            Boot held = bootRef.get();
            if (held == null) {
                return;
            }
            try {
                held.close();
            } catch (RuntimeException e) {
                // Still end: a shutdown that stopped half-way is not a reason to hang around holding the port.
                System.out.println("[hydra] the shutdown did not finish cleanly: " + e.getMessage());
            }
        };
        Runtime.getRuntime().addShutdownHook(new Thread(shutdown, "hydra-shutdown"));
        // One console for the life of the container: this process reads the host's standard input, and after a
        // handover it hands every line to the core that took the servers over rather than answering "not mine".
        Successor successor = new Successor();
        bootRef.get().panel().onCoreUpdate(updaterFor(bootRef, root, successor));
        try {
            bootRef.get().panel().start();
        } catch (Exception e) {
            // A handover that could not bind the port has to be reported to the core that is still waiting for
            // it, or that core would sit in front of a panel that never comes back.
            if (takingOver) {
                System.out.println("[hydra] this core could not take the panel over: " + e.getMessage());
            }
            throw e;
        }
        if (takingOver) {
            System.out.println("[hydra] took the panel over; the previous core keeps the container alive");
            net.hydra.core.HotUpdate.announceReady(root, takeover);
        }
        for (String line : bootRef.get().banner()) {
            System.out.println(line);
        }
        for (String failure : bootRef.get().failures()) {
            System.out.println("[hydra] autostart failed: " + failure);
        }
        for (String adopted : bootRef.get().adopted()) {
            System.out.println("[hydra] took over a running server: " + adopted);
        }
        for (String interrupted : bootRef.get().interruptedInstalls()) {
            System.out.println("[hydra] " + interrupted);
        }
        if (takingOver) {
            // An operator who updates twice in a row has to know where the console is, because the process that
            // reads it is the one the container started - this core's predecessor - and a build from before that
            // forwarding existed ignores everything typed there. Saying it here is the difference between "the
            // commands go to the core that runs them now" and knowing what to do about it.
            for (String line : consoleHandoverHint()) {
                System.out.println(line);
            }
        }
        System.out.println("[hydra] ready. Servers stay up until this process exits.");
        // Asked once, in the background: the panel is already serving, and a GitHub that is slow or blocked must
        // not delay a core that is ready.
        Thread updateCheck = new Thread(() -> reportUpdate(bootRef.get()), "hydra-update-check");
        updateCheck.setDaemon(true);
        // The single check at startup is the one an operator gets by default; a configuration may turn it off, and a
        // configuration may ask for a check every so many minutes instead. Both new settings are off by default.
        if (updateCheckEnabled(root, System.getenv())) {
            updateCheck.start();
        }
        int intervalMinutes = updateInterval(root, System.getenv());
        if (intervalMinutes > 0) {
            Thread interval = new Thread(() -> checkEvery(bootRef, root, intervalMinutes, successor),
                    "hydra-update-interval");
            interval.setDaemon(true);
            interval.start();
        }
        // A quiet panel keeps every heap page it ever committed, because nothing allocates enough to make the
        // collector look. This is what gives them back.
        Thread memory = new Thread(() -> trimWhenQuiet(bootRef), "hydra-memory");
        memory.setDaemon(true);
        memory.start();
        // Automatic updating, when the operator turned it on: after the panel is serving, so a check that cannot
        // answer never delays a core that is ready.
        if (autoUpdateEnabled(root, System.getenv())) {
            Thread auto = new Thread(() -> {
                Boot held = bootRef.get();
                if (held == null) {
                    return;
                }
                System.out.println("[hydra] automatic updating is on; checking for a newer release");
                if (!updateNow(held.updates(), root, updaterFor(bootRef, root, successor),
                        line -> System.out.println("[hydra] " + line))) {
                    System.out.println("[hydra] nothing was updated; this core keeps running as it is");
                }
            }, "hydra-auto-update");
            auto.setDaemon(true);
            auto.start();
        }
        watchConsole(holdingTheProcessOpen(shutdown), command -> handleConsoleCommand(command, root,
                () -> bootRef.get() == null ? null : bootRef.get().updates(),
                () -> updaterFor(bootRef, root, successor)), successor);
        bootRef.get().panel().join();
    }

    /**
     * What an operator needs to know about the console after this core took the panel over, and nothing more.
     *
     * <p>The console in the hosting panel belongs to the process the container started, which is this core's
     * predecessor: every line typed there is read by that process and has to be passed on, which is what this core
     * does when it is the one holding it and what a build from before that existed does not do at all. That is the
     * one situation where updating twice in a row looks like a broken feature, and it has one fix.
     */
    static List<String> consoleHandoverHint() {
        return List.of(
                "[hydra] the hosting console is passed to this core by the one that started the container",
                "[hydra] a command typed there that does nothing means that one is older than this build:"
                        + " restart the container once and the console follows every update after it");
    }

    /**
     * A shutdown that cannot be cut off by the panel closing underneath it.
     *
     * <p>The JVM ends when its last non-daemon thread does, and the threads that hold it are the panel's: a stop
     * word arrives, {@code Boot.close()} closes the panel first, and the process was then free to disappear in the
     * middle of the work that follows - asking every server to stop. An operator saw exactly that: the core printed
     * "stopping every server, then ending" and ended the same second, leaving every server to be killed with the
     * container instead, which is a world cut off in the middle of a save. So a non-daemon thread is held for
     * exactly as long as the shutdown runs. Nothing else about the process changes: a stop still ends it, through
     * System.exit, and a panel that dies on its own still takes the process with it.
     */
    static Runnable holdingTheProcessOpen(Runnable shutdown) {
        return () -> {
            java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
            Thread guard = new Thread(() -> {
                try {
                    finished.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "hydra-stop-guard");
            guard.setDaemon(false);
            guard.start();
            try {
                shutdown.run();
            } finally {
                finished.countDown();
            }
        };
    }

    /**
     * Checks the published releases and, when there is something newer, installs it and hands the core over.
     *
     * <p>The one piece of work behind the {@code update} console command, the panel's update endpoint and
     * automatic updating, so all three do exactly the same thing: a newer release is downloaded, checked against
     * the digest GitHub publishes, handed over to, and then left in place of the jar this container starts from,
     * so that a restart of the container runs it too. Nothing changes when there is nothing newer, when the
     * check cannot answer, or when the release cannot be installed.
     */
    static boolean updateNow(net.hydra.core.Updates check, Path root, PanelServlet.CoreUpdater handover,
                             java.util.function.Consumer<String> say) {
        if (!beginUpdate()) {
            // An automatic check and an operator are allowed to want the same thing at the same moment; two
            // handovers are not.
            say.accept("an update is already under way; nothing was changed");
            return false;
        }
        try {
            return updateHoldingTheRight(check, root, handover, say);
        } finally {
            endUpdate();
        }
    }

    /** The update itself, with the right to make one already taken. */
    private static boolean updateHoldingTheRight(net.hydra.core.Updates check, Path root,
                                                 PanelServlet.CoreUpdater handover,
                                                 java.util.function.Consumer<String> say) {
        // Always a live answer. An operator who typed `update` has just asked for exactly that, and a core started
        // days ago holds the answer from its start: a release published since then was reported as "nothing to
        // update to" for ever, which is what a real deployment hit. The panel's own endpoint keeps its ten-minute
        // memory because a screen may be reloaded; this does not.
        check.checkNow();
        net.hydra.core.Updates.Release release = check.available().orElse(null);
        if (release == null) {
            if (check.error() != null) {
                say.accept("the update check did not answer: " + check.error() + "; nothing was changed");
            } else {
                say.accept("version " + VERSION + " is the newest release; nothing to update to");
            }
            return false;
        }
        say.accept("version " + VERSION + " is running; " + release.tag() + " is published: installing it");
        Path downloaded;
        try {
            downloaded = check.download(release);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            say.accept("the update was interrupted; nothing was changed");
            return false;
        } catch (IOException e) {
            say.accept("the release could not be downloaded: " + e.getMessage() + "; nothing was changed");
            return false;
        }
        String name = downloaded.getFileName().toString();
        PanelServlet.Refusal refusal = handover.refuse(name);
        if (refusal != null) {
            say.accept("the downloaded core was refused: " + refusal.detail() + "; nothing was changed");
            return false;
        }
        say.accept("downloaded and verified " + name + "; handing the panel over to it");
        net.hydra.core.HotUpdate.Outcome outcome = handover.update(name, line -> say.accept(line));
        if (!outcome.success()) {
            say.accept("core update failed: " + outcome.message() + "; the core that is running was left alone");
            return false;
        }
        // The container starts the same file name on every restart, so the file this process runs from is where
        // the new core has to be left: an update that only lives until the next restart is not an update.
        Path inPlace = net.hydra.core.HotUpdate.installAsLaunchableJar(downloaded, root);
        say.accept(inPlace.getFileName().equals(downloaded.getFileName())
                ? "the new core runs from " + inPlace.getFileName() + "; a restart of the container still starts"
                        + " the old one"
                : "the new core was put in place of " + inPlace.getFileName() + ", so a restart starts it too");
        return true;
    }

    /**
     * What an operator may type on this core's own console, besides the words that stop it.
     *
     * <p>{@code update} asks for an update now; {@code autoupdate on} and {@code autoupdate off} decide whether
     * that happens by itself at every start. The choice is written into the configuration file, so it survives
     * the update it just allowed - and so an operator who cannot reach the volume can still turn it on from the
     * hosting panel's console, which is where they are when they need it.
     */
    static void handleConsoleCommand(String command, Path root,
                                     java.util.function.Supplier<net.hydra.core.Updates> check,
                                     java.util.function.Supplier<PanelServlet.CoreUpdater> handover) {
        String trimmed = command.trim().toLowerCase(java.util.Locale.ROOT);
        if (trimmed.equals("update")) {
            Thread worker = new Thread(() -> {
                net.hydra.core.Updates held = check.get();
                if (held == null) {
                    System.out.println("[hydra] this core handed its servers over; the commands go to the core"
                            + " that runs them now");
                    return;
                }
                System.out.println("[hydra] checking " + held.repository() + " for a newer release");
                if (!updateNow(held, root, handover.get(), line -> System.out.println("[hydra] " + line))) {
                    System.out.println("[hydra] the core keeps running as it is");
                }
            }, "hydra-console-update");
            worker.setDaemon(true);
            worker.start();
            return;
        }
        if (trimmed.startsWith("autoupdate")) {
            String argument = trimmed.substring("autoupdate".length()).trim();
            if (!argument.equals("on") && !argument.equals("off")) {
                System.out.println("[hydra] automatic updating is "
                        + (autoUpdateEnabled(root, System.getenv()) ? "on" : "off")
                        + "; type <autoupdate on> or <autoupdate off> to change it");
                return;
            }
            boolean on = argument.equals("on");
            Path file = root.resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME);
            try {
                net.hydra.core.CoreConfig.load(file, java.util.Map.of()).withAutoUpdate(on).save(file);
            } catch (IOException | RuntimeException e) {
                System.out.println("[hydra] automatic updating could not be turned " + (on ? "on" : "off") + ": "
                        + e.getMessage());
                return;
            }
            boolean effective = autoUpdateEnabled(root, System.getenv());
            System.out.println("[hydra] automatic updating is " + (on ? "on" : "off") + " from the next start; it"
                    + " is written to " + file.getFileName()
                    + (effective == on ? "" : " (the host's HYDRA_AUTO_UPDATE overrides the file)"));
            return;
        }
        System.out.println("[hydra] ignored console input <" + command + ">; this core understands <stop>,"
                + " <update> and <autoupdate on|off>");
    }

    /**
     * Whether automatic updating is on, as the host's environment and the configuration file say right now.
     *
     * <p>Read rather than remembered: an operator can turn it on from the console of a running core, and the
     * panel answers about the file that will be read at the next start.
     */
    static boolean autoUpdateEnabled(Path root, java.util.Map<String, String> environment) {
        return net.hydra.core.CoreConfig.autoUpdateIn(
                root.resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME), environment);
    }

    /**
     * Gives back the heap of a panel nobody is using.
     *
     * <p>Once a minute, one decision and nothing else. A panel with a server running never reaches the decision, a
     * panel somebody is clicking in does not either, and the collection itself happens at most every ten minutes.
     * Without this a quiet panel holds every page it ever committed, which is exactly what a container counts.
     */
    private static void trimWhenQuiet(java.util.concurrent.atomic.AtomicReference<Boot> live) {
        long lastTrim = 0;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(java.time.Duration.ofMinutes(1).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            Boot boot = live.get();
            if (boot == null || System.currentTimeMillis() - lastTrim < java.time.Duration.ofMinutes(10).toMillis()) {
                continue;
            }
            java.lang.management.MemoryUsage heap = net.hydra.core.MemoryTrim.heap();
            long quiet = System.currentTimeMillis() - boot.panel().lastRequestAt();
            if (net.hydra.core.MemoryTrim.shouldTrim(heap.getUsed(), heap.getCommitted(),
                    boot.core().runningCount(), quiet)) {
                net.hydra.core.MemoryTrim.trim();
                lastTrim = System.currentTimeMillis();
            }
        }
    }

    /**
     * Whether the one check at startup happens, as the host's environment and the configuration file say now.
     */
    static boolean updateCheckEnabled(Path root, java.util.Map<String, String> environment) {
        return net.hydra.core.CoreConfig.updateCheckIn(
                root.resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME), environment);
    }

    /** Minutes between background update checks, 0 meaning never, as the environment and the file say now. */
    static int updateInterval(Path root, java.util.Map<String, String> environment) {
        return net.hydra.core.CoreConfig.updateIntervalIn(
                root.resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME), environment);
    }

    /**
     * Checks for a newer release every so many minutes, and installs what it finds.
     *
     * <p>Off unless the configuration asks for it: an unattended update costs a few seconds of panel time, and that
     * is a decision an operator makes, not one this core makes for them.
     */
    private static void checkEvery(java.util.concurrent.atomic.AtomicReference<Boot> live, Path root, int minutes,
                                   Successor successor) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(java.time.Duration.ofMinutes(Math.max(1, minutes)).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            Boot boot = live.get();
            if (boot == null) {
                continue;
            }
            System.out.println("[hydra] checking for a newer release, as configured, every " + minutes + " minutes");
            boolean updated = updateNow(boot.updates(), root, updaterFor(live, root, successor),
                    line -> System.out.println("[hydra] " + line));
            if (updated) {
                // The handover has happened: the new core owns the panel, and this thread has nothing left to do.
                return;
            }
        }
    }

    /**
     * Says once whether a newer release of this core exists.
     *
     * <p>It is a line in the log and nothing more: the panel works without it, and an operator who cannot reach
     * GitHub is told why rather than left comparing version numbers by hand.
     */
    private static void reportUpdate(Boot boot) {
        net.hydra.core.Updates check = boot.updates();
        try {
            check.checkNow();
            net.hydra.core.Updates.Release release = check.latest().orElse(null);
            if (release == null) {
                System.out.println("[hydra] the update check did not answer: " + check.error());
            } else if (check.newer(release)) {
                System.out.println("[hydra] version " + VERSION + " is running; " + release.tag()
                        + " is the newest release: " + release.htmlUrl());
                System.out.println("[hydra] it can be installed without stopping a server: POST"
                        + " /api/client/system/updates with {\"confirmed\": true}");
            } else {
                System.out.println("[hydra] version " + VERSION + " is the newest release");
            }
        } catch (RuntimeException e) {
            System.out.println("[hydra] the update check did not answer: " + e);
        }
    }

    /**
     * Watches this process's own standard input for the host's stop command.
     *
     * <p>A Pterodactyl egg ends a server in one of two ways: a signal, or a command written to the server's
     * standard input - {@code process_configuration.stop = {"type":"command","value":"stop"}}. This core *is*
     * the "Minecraft server" inside the container, so that command arrives here. A core that does not read it
     * cannot be stopped: Wings marks the server stopping, holds its power lock for ten minutes waiting for a
     * process that will never end, and refuses every further attempt with "another power action is currently
     * being processed" - the hosting panel's Stop then only appears to work after a kill.
     */
    private static void watchConsole(Runnable shutdown, java.util.function.Consumer<String> commands,
                                     Successor successor) {
        Thread worker = new Thread(() -> {
            try (java.io.BufferedReader console = new java.io.BufferedReader(
                    new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8))) {
                watchForStopCommand(console, shutdown, () -> System.exit(0), commands, successor);
            } catch (IOException e) {
                // Standard input ended with the container: there is nothing left to read and nothing to do.
            }
        }, "hydra-console-input");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * The host's stop command, read line by line off this process's standard input.
     *
     * <p>{@code stop} is what the egg sends, and an operator who types on the hosting console types the same
     * handful of words; anything else is echoed back with a hint rather than swallowed, because silence reads
     * as "this core is broken". The caller ends the process after {@code shutdown} has run.
     */
    static void watchForStopCommand(java.io.BufferedReader input, Runnable shutdown, Runnable exit)
            throws IOException {
        watchForStopCommand(input, shutdown, exit, command ->
                System.out.println("[hydra] ignored console input <" + command + ">; this core ends on <stop>"));
    }

    /**
     * The same, with everything that is not a stop word handed to the caller.
     *
     * <p>A second signature on purpose: the loop that ends this core and the commands an operator may type are
     * two different things, and what can be asked for should be able to grow without that loop changing.
     */
    static void watchForStopCommand(java.io.BufferedReader input, Runnable shutdown, Runnable exit,
                                    java.util.function.Consumer<String> commands) throws IOException {
        watchForStopCommand(input, shutdown, exit, commands, new Successor());
    }

    /**
     * The same, on a core that may have handed its servers over to another one.
     *
     * <p>Once that has happened the console belongs to the core that runs the servers: every line - including a
     * stop word, which must stop them rather than end this keeper underneath them - is written to the successor.
     * Nothing is handled here, because nothing here owns anything any more.
     */
    static void watchForStopCommand(java.io.BufferedReader input, Runnable shutdown, Runnable exit,
                                    java.util.function.Consumer<String> commands, Successor successor)
            throws IOException {
        String line;
        while ((line = input.readLine()) != null) {
            String command = line.trim();
            if (command.isEmpty()) {
                continue;
            }
            if (successor.handedOver()) {
                successor.forward(command);
                continue;
            }
            if (STOP_COMMANDS.contains(command.toLowerCase(java.util.Locale.ROOT))) {
                System.out.println("[hydra] the host asked this core to stop: stopping every server, then ending");
                System.out.flush();
                try {
                    shutdown.run();
                } finally {
                    // Ending the process is unconditional: an operator who asked for a stop has to get one.
                    exit.run();
                }
                return;
            }
            commands.accept(command);
        }
    }

    /** The stop command an egg sends, plus the everyday ways an operator types the same thing. */
    private static final java.util.Set<String> STOP_COMMANDS = java.util.Set.of("stop", "end", "exit", "quit");

    /**
     * The core that took this one's place, and the console this process forwards to it.
     *
     * <p>The container's standard input belongs to the process the host started - the one this core is, and then
     * the keeper it becomes - so a successor spawned by a handover gets a pipe of its own that nobody would ever
     * write to. It answered everything on its own console only after a restart, which is what an operator hit:
     * `update` typed after an update told them the commands "go to the core that runs them now", and there was no
     * way to reach that core at all. So the console this process reads is handed on, line by line, exactly as if
     * it had been typed into the core that now owns the servers.
     */
    static final class Successor {

        private final java.util.concurrent.atomic.AtomicReference<Process> process =
                new java.util.concurrent.atomic.AtomicReference<>();

        /** The handover is complete: from here the console belongs to the core that took the servers over. */
        void tookOver(Process started) {
            process.set(started);
        }

        boolean handedOver() {
            return process.get() != null;
        }

        /** One line off the host's console, written to the core that runs the servers now. */
        void forward(String line) {
            Process current = process.get();
            if (current == null) {
                return;
            }
            try {
                java.io.OutputStream in = current.getOutputStream();
                in.write((line + System.lineSeparator()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                in.flush();
            } catch (IOException e) {
                System.out.println("[hydra] the core that runs the servers could not be reached (" + e.getMessage()
                        + "); it may have ended");
            }
        }
    }

    /**
     * True when a handover started this process, rather than the host.
     *
     * <p>The handover gives its successor the takeover token in the environment; the host never does. That is the
     * difference between the process the container was opened with and one that inherited a container already kept
     * alive by the process above it, and only the first one speaks for the container.
     */
    static boolean startedByHandover() {
        String takeover = System.getenv(net.hydra.core.HotUpdate.TAKEOVER_KEY);
        return takeover != null && !takeover.isBlank();
    }

    /**
     * Ends this container when the core that took the panel over ends.
     *
     * <p>A keeper exists to keep the container alive for its successor and for nothing else: once the successor is
     * gone there is no panel and no servers, and a container the host still counts as serving - because its main
     * process is alive - is worse than one that ends and is restarted by the host's own policy.
     *
     * <p>Only the process the host started speaks for the container. A keeper is itself a successor when a core has
     * been replaced twice without a restart: its own predecessor is still alive and still watching, so the container
     * has not ended when the keeper goes. Announcing it from every keeper printed the same line once per update and
     * claimed an ending that had not happened yet.
     *
     * @param containerInit whether this process is the one the host started, rather than a successor keeping it
     */
    static void endWhenSuccessorEnds(Process successor, boolean containerInit, Runnable end,
                                     java.io.PrintStream console) {
        Thread watcher = new Thread(() -> {
            try {
                successor.waitFor();
                // A moment for the successor's last lines to reach the console this process is still pumping:
                // "the host asked this core to stop" is exactly what an operator is looking for afterwards.
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (containerInit) {
                console.println("[hydra] the core that took the panel over has ended; this container ends with it");
                console.flush();
            }
            end.run();
        }, "hydra-successor-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    /**
     * Replacing this core with another jar, while the Minecraft servers keep running.
     *
     * <p>Three things make it a handover rather than a restart: the new jar is proven to start before anything
     * changes, the panel port is released only after that, and the running servers are never touched - the new
     * core finds them by their pid files. This process stays alive afterwards because the container dies with
     * it; it stops listening, lets go of the servers, and drains what is left of their output so no child ever
     * sees a closed pipe. The memory it holds after that is a JVM with a stopped listener.
     */
    public static PanelServlet.CoreUpdater updaterFor(java.util.concurrent.atomic.AtomicReference<Boot> live,
                                                      Path root) {
        return updaterFor(live, root, new Successor());
    }

    /** The same, telling the caller who took the panel over, so its console can follow. */
    public static PanelServlet.CoreUpdater updaterFor(java.util.concurrent.atomic.AtomicReference<Boot> live,
                                                      Path root, Successor successor) {
        return new PanelServlet.CoreUpdater() {

            @Override
            public PanelServlet.Refusal refuse(String file) {
                Boot boot = live.get();
                if (boot == null) {
                    return new PanelServlet.Refusal(409, "ConflictHttpException",
                            "this core has already handed its servers over; the running one answers the panel");
                }
                Path jar = root.resolve(file).normalize();
                if (!jar.startsWith(root)) {
                    return new PanelServlet.Refusal(422, "InvalidRequestException",
                            "the jar has to be inside the volume: " + file);
                }
                try {
                    net.hydra.core.HotUpdate.plan(jar, boot.javaExecutable(), root);
                    return null;
                } catch (CoreException e) {
                    int status = switch (e.kind()) {
                        case CONFLICT -> 409;
                        case INVALID -> 422;
                        case FAILED -> 500;
                        case NOT_FOUND -> 404;
                    };
                    String type = switch (status) {
                        case 409 -> "ConflictHttpException";
                        case 404 -> "NotFoundHttpException";
                        case 500 -> "ServerErrorException";
                        default -> "InvalidRequestException";
                    };
                    return new PanelServlet.Refusal(status, type, e.getMessage());
                }
            }

            /**
             * Hands the panel over to a jar, and never lets a failure take the panel with it.
             *
             * <p>A handover that fails takes the process with it, and standard output goes with the process - which
             * is exactly when somebody needs to read what happened. So every step is written to
             * <code>runtime/handover.log</code> as well as to the console, and any failure brings the panel back:
             * a panel that is down is a core nobody can reach or fix.
             */
            @Override
            public net.hydra.core.HotUpdate.Outcome update(String file, java.util.function.Consumer<String> log) {
                java.util.function.Consumer<String> console = log;
                log = line -> {
                    console.accept(line);
                    recordHandover(root, line);
                };
                if (!beginUpdate()) {
                    // The panel's endpoint and an automatic check can be asked for the same thing at the same
                    // moment, and two handovers would fight for the port and for the file they both run from.
                    return new net.hydra.core.HotUpdate.Outcome(false, "an update is already under way", 0L);
                }
                try {
                    return handover(file, log);
                } catch (RuntimeException | Error e) {
                    recordHandover(root, "the handover stopped with " + e);
                    log.accept("the handover stopped with " + e + "; the panel is being brought back");
                    Boot held = live.get();
                    if (held != null) {
                        try {
                            held.panel().start();
                            recordHandover(root, "the panel is listening again");
                        } catch (Exception again) {
                            recordHandover(root, "the panel could not be restarted: " + again.getMessage());
                        }
                    }
                    return new net.hydra.core.HotUpdate.Outcome(false, "the handover failed: " + e, 0L);
                } finally {
                    endUpdate();
                }
            }

            /** One line of a handover, appended where it survives the process that wrote it. */
            private static void recordHandover(Path root, String line) {
                try {
                    Path file = root.resolve("runtime").resolve("handover.log");
                    java.nio.file.Files.createDirectories(file.getParent());
                    java.nio.file.Files.writeString(file, java.time.Instant.now() + "  " + line
                            + System.lineSeparator(), java.nio.charset.StandardCharsets.UTF_8,
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                } catch (IOException | RuntimeException ignored) {
                    // The journal is for the operator, not for the handover: never fail one over a line it cannot write.
                }
            }

            private net.hydra.core.HotUpdate.Outcome handover(String file, java.util.function.Consumer<String> log) {
            Boot boot = live.get();
            if (boot == null) {
                return new net.hydra.core.HotUpdate.Outcome(false,
                        "this core has already handed its servers over", 0L);
            }
            Path jar = root.resolve(file).normalize();
            if (!jar.startsWith(root)) {
                return new net.hydra.core.HotUpdate.Outcome(false,
                        "the jar has to be inside the volume: " + file, 0L);
            }
            String token = java.util.UUID.randomUUID().toString();
            net.hydra.core.HotUpdate.Plan plan;
            try {
                plan = net.hydra.core.HotUpdate.plan(jar, boot.javaExecutable(), root);
            } catch (CoreException e) {
                return new net.hydra.core.HotUpdate.Outcome(false, e.getMessage(), 0L);
            }
            // Once the panel stops, nothing daemon is left to hold this process up - and this process must not
            // exit, because the container and every Minecraft server go with it. So the handover holds it.
            java.util.concurrent.CountDownLatch keepAlive = new java.util.concurrent.CountDownLatch(1);
            Thread watchdog = new Thread(() -> {
                try {
                    keepAlive.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "hydra-core-watchdog");
            watchdog.setDaemon(false);
            watchdog.start();
            log.accept("checked " + plan.jar().getFileName() + " (" + plan.digest().substring(0, 12) + "...)");
            List<String> command = new ArrayList<>();
            command.add(boot.javaExecutable().toString());
            // The same JVM flags this core was started with, so the successor has the memory and the settings
            // the host gave us rather than a guess of our own.
            command.addAll(java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
            // A core that is later replaced becomes a keeper, and a keeper that never collects anything keeps its
            // heap. G1 can be told to look at an idle JVM periodically; the flag is only added when the running
            // JVM is actually using G1, because an unknown -XX flag stops a JVM from starting at all.
            boolean g1 = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                    .noneMatch(argument -> argument.startsWith("-XX:+Use") && argument.endsWith("GC"))
                    || java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()
                            .contains("-XX:+UseG1GC");
            if (g1) {
                command.add("-XX:G1PeriodicGCInterval=300000");
                command.add("-XX:G1PeriodicGCSystemLoadThreshold=0");
            }
            command.add("-jar");
            command.add(jar.toString());
            java.util.concurrent.atomic.AtomicReference<Process> started = new java.util.concurrent.atomic.AtomicReference<>();
            net.hydra.core.HotUpdate.Spawner spawner = (spawnCommand, directory, takeToken) -> {
                ProcessBuilder builder = new ProcessBuilder(spawnCommand)
                        .directory(directory.toFile())
                        .redirectErrorStream(true);
                builder.environment().put(net.hydra.core.HotUpdate.TAKEOVER_KEY, takeToken);
                Process spawned = builder.start();
                started.set(spawned);
                Thread pump = new Thread(() -> {
                    try (var in = spawned.getInputStream()) {
                        in.transferTo(System.out);
                    } catch (IOException ignored) {
                        // The successor's output ends when the successor does.
                    }
                }, "hydra-successor-console");
                pump.setDaemon(true);
                pump.start();
                return spawned;
            };
            net.hydra.core.HotUpdate.Outcome outcome = net.hydra.core.HotUpdate.takeOver(command, root, token,
                    spawner, () -> {
                        try {
                            boot.panel().stop();
                        } catch (Exception e) {
                            log.accept("the panel listener did not stop: " + e.getMessage());
                        }
                    }, log);
            if (outcome.success()) {
                boot.core().releaseForHandover();
                // The console follows the servers: this process owns the container's standard input, so from here
                // every line the host writes is handed to the core that actually runs them, and this container ends
                // when that core does.
                Process child = started.get();
                if (child != null) {
                    successor.tookOver(child);
                    endWhenSuccessorEnds(child, !startedByHandover(), () -> System.exit(0), System.out);
                }
                // Everything this process was is now the successor's: let go of it, so that a keeper costs a
                // quiet JVM rather than a whole panel. Without this the graph stays reachable from here for ever
                // and the heap it occupies can never be collected.
                live.set(null);
                System.gc();
                log.accept(net.hydra.core.HotUpdate.weAreContainerInit()
                        ? "the core was replaced; this process now only keeps the container alive for the new one"
                        : "the core was replaced; this process keeps the container alive until it is restarted");
            } else {
                try {
                    boot.panel().start();
                    log.accept("the panel is listening again");
                } catch (Exception e) {
                    log.accept("the panel could not be restarted: " + e.getMessage());
                }
                // The panel is serving again, so the ordinary reason to stay alive is back.
                keepAlive.countDown();
            }
            System.out.flush();
            return outcome;
            }
        };
    }

    /**
     * What {@link #boot} produced: the running core, the panel (constructed but not yet bound), what
     * to print, and which servers refused to start.
     */
    public record Boot(Core core, PanelServer panel, List<String> banner, List<String> failures,
                       List<String> adopted, List<String> interruptedInstalls, net.hydra.core.Updates updates,
                       Path javaExecutable) implements AutoCloseable {

        @Override
        public void close() {
            if (core.handedOver()) {
                // A core update took the servers over: stopping them now would stop somebody else's servers.
                System.out.println("[hydra] this core handed its servers over; nothing here is ours to stop");
                return;
            }
            try {
                panel.close();
            } finally {
                core.close();
            }
        }
    }

    /**
     * Where the address the panel is announced on comes from. A seam, because finding it means asking the
     * internet, and a test that boots the core should not.
     */
    public interface AddressResolver {
        String resolve(String configured, Map<String, String> environment);
    }

    /**
     * Reads the configuration, opens the state file, creates the first account, starts the servers
     * marked autostart and describes the result. Kept separate from {@link #main} so that it can be
     * tested without binding a port or blocking the process.
     */
    public static Boot boot(Map<String, String> environment, Path root) throws IOException, CoreException {
        return boot(environment, root, PublicAddress::resolved);
    }

    /** The same, with the address decided by the caller. */
    public static Boot boot(Map<String, String> environment, Path root, AddressResolver addresses)
            throws IOException, CoreException {
        return boot(environment, root, addresses, null);
    }

    /**
     * The same, with the update check supplied by the caller.
     *
     * <p>Null means the real one: this core's own published releases on GitHub. A test has no internet, so it
     * says what the releases are and no request is made anywhere.
     */
    public static Boot boot(Map<String, String> environment, Path root, AddressResolver addresses,
                            net.hydra.core.Updates check) throws IOException, CoreException {
        CoreConfig config = CoreConfig.load(root.resolve(CoreConfig.CONFIG_FILE_NAME), environment);
        // One host JVM, several Minecraft versions: any version the host does not have is fetched as a
        // portable JRE into the volume, per version, and verified on the way in.
        JavaRuntimes runtimes = JavaRuntimes.overHttp(root);
        Core core = Core.withJavaResolver(root, config, new Core.JavaResolver() {
            @Override
            public Path executableFor(String majorVersion) throws IOException {
                return runtimes.executableFor(majorVersion).executable();
            }

            @Override
            public Path existingFor(String majorVersion) {
                JavaRuntimes.Resolved resolved = runtimes.existingFor(majorVersion);
                return resolved == null ? null : resolved.executable();
            }
        });

        // Before anything else reads the server list: a volume that came from the previous core is
        // adopted here, so the panel opens on the servers that already exist rather than on nothing.
        List<String> adoption = core.adoptExisting();
        // An install that was interrupted by this container being killed leaves a server with no jar and no
        // reason anywhere, so it is reported here, where the hosting console will show it.
        List<String> interruptedInstalls = core.interruptedInstalls();

        Path runtime = root.resolve("runtime");
        UserStore users = new UserStore(runtime.resolve("users.json"));
        GrantStore grants = new GrantStore(runtime.resolve("grants.json"));
        InviteStore invites = new InviteStore(runtime.resolve("invites.json"));
        ActivityLog activity = new ActivityLog(runtime.resolve("activity.jsonl"));
        Backups backups = new Backups(root.resolve("runtime/backups"));
        SoftwareCatalog software = SoftwareCatalog.overHttp();
        byte[] panelSecret = PanelTokens.loadOrCreateSecret(runtime.resolve("panel.key"));
        PanelTokens tokens = new PanelTokens(panelSecret, SESSION_LIFETIME);
        Authorizer authorizer = new Authorizer(grants);
        Schedules schedules = new Schedules(root.resolve("runtime/schedules.json"));
        ApiKeys apiKeys = new ApiKeys(runtime.resolve("api-keys.json"));
        net.hydra.core.Marketplace marketplace = net.hydra.core.Marketplace.overHttp();
        net.hydra.core.CurseForge curseForge = net.hydra.core.CurseForge.overHttp();
        Modpacks modpacks = Modpacks.overHttp(root, marketplace, curseForge);
        PanelServlet servlet = new PanelServlet(
                core, config, users, grants, invites, activity, software, backups, tokens, authorizer, new WebAssets(),
                SESSION_LIFETIME, panelSecret, marketplace, schedules, apiKeys, modpacks);
        // Where newer versions of this core are published, so that the panel can answer "is there an update"
        // rather than leaving an operator to compare version numbers by hand.
        net.hydra.core.Updates updates = check != null ? check
                : new net.hydra.core.Updates(net.hydra.core.Updates.DEFAULT_REPOSITORY, VERSION, root);
        servlet.onUpdates(updates);
        PanelServer panel = new PanelServer(config.listenHost(), config.listenPort(), servlet, core, panelSecret);

        // A schedule is a promise that something happens at a time; nothing about it belongs in a request.
        Scheduler scheduler = new Scheduler(schedules, new ScheduleActions(core, backups),
                (serverId, message) -> System.out.println("[hydra] schedule: " + message)).start();

        List<String> banner = new ArrayList<>();
        banner.add(NAME + " " + VERSION);
        banner.add("  root           : " + root);
        Path configFile = root.resolve(CoreConfig.CONFIG_FILE_NAME);
        // Asking the internet what our address is, is a boot-time question: an operator needs an address to
        // open, and no request should ever wait on somebody else's server to render a page.
        String address = addresses == null ? "" : addresses.resolve(config.publicAddress(), environment);
        int panelPort = config.listenPort();
        banner.add("  panel          : " + (address.isEmpty()
                ? "port " + panelPort + " on this node's address (it could not be detected from inside the"
                        + " container; set publicAddress in " + CoreConfig.CONFIG_FILE_NAME + " to pin it)"
                : PublicAddress.asUrl(address, panelPort) + "/"));
        banner.add("  bind           : " + config.listenHost() + ":" + panelPort + " (inside the container)");
        banner.add("  public port    : " + config.primaryPort() + " (from the host)");
        banner.add("  owned ports    : " + (config.ownedPorts().isEmpty() ? "none declared" : config.ownedPorts().toString()));
        banner.add("  memory ceiling : " + (config.memoryLimitMb() > 0
                ? config.memoryLimitMb() + " MB (from the host)"
                : "unknown - the host did not tell us"));
        banner.add("  host jvm       : " + javaExecutable() + " (Java " + JavaRuntimes.hostMajor() + ")");
        banner.add("  other versions : fetched into runtime/jre/ on demand (Java " + String.join(", ", JavaRuntimes.SUPPORTED) + ")");
        if (config.database().isLocal()) {
            banner.add("  database       : local MariaDB " + net.hydra.core.LocalMariaDb.RELEASE
                    + " (fetching into runtime/db/ in the background; started by the first database a"
                    + " server creates)");
        } else if (config.database().isConfigured()) {
            banner.add("  database       : " + config.database().host() + ":" + config.database().port());
        }
        banner.add("  servers        : " + core.instances().size());
        // What the JVM was allowed to grow to, next to what it is actually using: the question "why does a panel
        // with nothing running hold hundreds of megabytes" is answered by the second number, and the first one is
        // where that allowance comes from.
        java.lang.management.MemoryUsage heap = net.hydra.core.MemoryTrim.heap();
        banner.add("  heap           : " + (heap.getUsed() / (1024 * 1024)) + " MB in use, "
                + (heap.getCommitted() / (1024 * 1024)) + " MB committed"
                + (heap.getMax() > 0 ? ", up to " + (heap.getMax() / (1024 * 1024)) + " MB allowed" : ""));
        if (net.hydra.core.MemoryTrim.maxHeap() > 2L * 1024 * 1024 * 1024) {
            banner.add("                   an idle panel needs a few tens of megabytes; -Xmx512M in the start"
                    + " command makes that allowance honest");
        }
        banner.add("  client api     : same port, Authorization: Bearer <key> from Account > API Credentials");
        banner.addAll(adoption.stream().map(note -> "  adoption       : " + note).toList());
        CoreConfig.Owner settled = null;
        try {
            settled = settleAccount(config, users, banner);
        } catch (IOException e) {
            banner.add("  WARNING        : the owner account could not be stored: " + e.getMessage());
        }
        if (!core.recoveryReport().isEmpty()) {
            banner.add("  WARNING        : " + core.recoveryReport());
        }
        if (!users.recoveryReport().isEmpty()) {
            banner.add("  WARNING        : " + users.recoveryReport());
        }
        if (!grants.recoveryReport().isEmpty()) {
            banner.add("  WARNING        : " + grants.recoveryReport());
        }
        if (!invites.recoveryReport().isEmpty()) {
            banner.add("  WARNING        : " + invites.recoveryReport());
        }
        if (!java.nio.file.Files.isRegularFile(configFile)) {
            // The operator asked the panel to remember what it decided, not to say it once and forget it.
            // Written whenever the file is missing, whatever the accounts look like: a configuration file that
            // was deleted is back on the next boot, and a panel that kept its accounts in runtime/users.json is
            // not left without one for ever. With no account at all the generated owner goes in; with accounts
            // already there the owner stays in that file, because the panel keeps only the password's hash.
            try {
                config.withOwner(settled != null ? settled : config.owner())
                        .withPublicAddress(config.publicAddress())
                        .save(configFile);
                banner.add("  configuration  : wrote " + CoreConfig.CONFIG_FILE_NAME + " with the settings in use "
                        + (settled != null
                                ? "(the owner password in it created the account; the panel owns it from now on)"
                                : "(the accounts stay in runtime/users.json)"));
            } catch (IOException e) {
                banner.add("  WARNING        : " + CoreConfig.CONFIG_FILE_NAME + " could not be written: "
                        + e.getMessage());
            }
        }
        List<String> marked = core.instances().stream().filter(net.hydra.core.Instance::autostart)
                .map(net.hydra.core.Instance::id).toList();
        banner.add("  autostart      : " + (marked.isEmpty()
                ? "no server is marked to start with the core"
                : "marked to start with the core: " + String.join(", ", marked)));
        // A server that is already running belongs to whoever started it; taking it over here, before
        // autostart, is what makes a core update invisible to the people playing on one.
        List<String> adopted = core.adoptRunning();
        List<String> failures = core.startAutostart();
        return new Boot(core, panel, List.copyOf(banner), List.copyOf(failures), List.copyOf(adopted),
                List.copyOf(interruptedInstalls), updates, javaExecutable());
    }

    /**
     * The account the operator signs in with, and the credentials the configuration file should record.
     *
     * <p>Credentials named in the configuration are applied to the stored account (hashed, never kept as
     * plaintext in the user file); with no configuration a fresh administrator is created with a generated
     * password, printed once here and written into the new configuration file so it is not only in a log.
     *
     * <p>When accounts already exist but the configuration names no owner, the owner account is read from
     * runtime/users.json and named in the banner: its password is whatever was set in the panel, now hashed,
     * and there is nothing to print.
     */
    private static CoreConfig.Owner settleAccount(CoreConfig config, UserStore users,
                                                  List<String> banner) throws IOException {
        if (config.owner().isConfigured()) {
            UserStore.User owner = users.ensureOwner(config.owner().username(), config.owner().email(),
                    config.owner().password());
            banner.add("  owner          : " + owner.username() + " (password from " + CoreConfig.CONFIG_FILE_NAME
                    + ")");
            return new CoreConfig.Owner(owner.username(), config.owner().password(), owner.email());
        }
        Optional<String> generated = users.bootstrapAdminIfEmpty();
        if (generated.isPresent()) {
            banner.add("  owner          : admin");
            // Shown once and only once. Every later boot reads the account from runtime/users.json and says only
            // where the password is kept, because this console ends up in screenshots and support tickets.
            banner.add("  owner password : " + generated.get());
            banner.add("  IMPORTANT      : it is written into " + CoreConfig.CONFIG_FILE_NAME
                    + " and is not printed again; change it after signing in");
            return new CoreConfig.Owner("admin", generated.get(), "");
        }
        Optional<UserStore.User> existing = users.all().stream()
                .filter(UserStore.User::owner)
                .findFirst()
                .or(() -> users.all().stream().filter(UserStore.User::isAdmin).findFirst());
        banner.add("  owner          : " + existing
                .map(user -> user.username()
                        + " (account in runtime/users.json; the password is the one set in the panel)")
                .orElse("see runtime/users.json"));
        return null;
    }

    /** What a schedule's steps actually do: the three things the interface offers. */
    private record ScheduleActions(Core core, Backups backups) implements Scheduler.Actions {

        @Override
        public void command(String serverId, String command) throws CoreException {
            core.command(serverId, command);
        }

        @Override
        public void power(String serverId, String action) throws CoreException {
            switch (action.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "start" -> core.start(serverId);
                case "stop" -> core.stop(serverId, Core.DEFAULT_STOP_GRACE);
                case "restart" -> {
                    core.stop(serverId, Core.DEFAULT_STOP_GRACE);
                    core.start(serverId);
                }
                case "kill" -> core.kill(serverId);
                default -> throw new CoreException(CoreException.Kind.INVALID,
                        "a schedule cannot do power <" + action + ">");
            }
        }

        @Override
        public void backup(String serverId, String name) throws Exception {
            Backups.Backup backup = backups.create(serverId, core.instanceDirectory(serverId),
                    name.isBlank() ? "scheduled-" + System.currentTimeMillis() : name, "", false);
            System.out.println("[hydra] schedule: backup " + backup.name() + " created for " + serverId);
        }
    }

    /** The JVM we are running on: the host gave us one, and every version it lacks is fetched. */
    public static Path javaExecutable() {
        String binary = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", binary);
    }
}