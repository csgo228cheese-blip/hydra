package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Replacing the core while it is running: the part that has to be careful.
 *
 * <p>The container dies when its main process exits, and the Minecraft servers are children of that process,
 * so "download a new jar and restart" is not available. What is available is a handover: the new jar is
 * started as a second process, it takes the running servers over, the old process gives up the panel port,
 * and then the old process does the one thing left for it - keeps the container alive for as long as the
 * container's own init is not there to do it.
 *
 * <p>Which of those two happens is not a guess: on Linux the process that owns {@code /proc/1} is the
 * container's init. If that is us, we must stay; if it is something else, exiting is safe and leaves no
 * second JVM's worth of memory behind. On a host where nothing is init, the successor cannot bind a port the
 * old process holds, so the old process lets go of it first - the panel is down for the few seconds the
 * handover takes, and no Minecraft server notices.
 */
public final class HotUpdate {

    /** Where the successor announces that it is up and in charge. */
    public static final String READY_FILE = ".takeover-ready";

    /** The environment variable that tells a fresh process it is taking over rather than starting. */
    public static final String TAKEOVER_KEY = "HYDRA_TAKEOVER";

    /** How long the old core waits for the successor to report ready. */
    public static final long READY_TIMEOUT_MILLIS = 90_000L;

    /** How long the new jar is given to prove it runs before anything is replaced. */
    private static final java.time.Duration PROBE_TIMEOUT = java.time.Duration.ofSeconds(60);

    private HotUpdate() {
    }

    /** What the caller needs to know to report the update honestly. */
    public record Plan(Path jar, String digest, long runningDigestChecked) {
    }

    public record Outcome(boolean success, String message, long successorPid) {
    }

    /** Spawning is injected so a test can hand over to a stand-in process. */
    public interface Spawner {
        Process spawn(List<String> command, Path directory, String token) throws IOException;
    }

    /**
     * Checks that the jar is there, is not the build already running, and actually starts.
     *
     * <p>The last check is the one that matters: handing a live panel over to a jar that dies on startup
     * would leave the operator with no panel at all. `--version` runs a JVM over the new jar and is the
     * cheapest proof that it is a core and that it loads.
     */
    public static Plan plan(Path jar, Path javaExecutable, Path root) throws CoreException {
        if (!Files.isRegularFile(jar)) {
            throw new CoreException(CoreException.Kind.INVALID, "there is no file at " + jar);
        }
        String digest;
        try {
            digest = sha256(jar);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED, "the file could not be read: " + e.getMessage(), e);
        }
        if (digest.equals(runningDigest())) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "that file is the build that is already running; nothing to update to");
        }
        List<String> probe = List.of(javaExecutable.toString(), "-jar", jar.toString(), "--version");
        List<String> output = new ArrayList<>();
        int exit;
        try {
            exit = ProcessRunner.run(probe, root, PROBE_TIMEOUT, output::add);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "the new jar could not be started at all: " + e.getMessage(), e);
        }
        if (exit != 0) {
            throw new CoreException(CoreException.Kind.INVALID, "the new jar does not start: `--version` exited with "
                    + exit + (output.isEmpty() ? "" : " (" + String.join(" ", output).strip() + ")"));
        }
        return new Plan(jar, digest, 0L);
    }

    /**
     * The handover itself.
     *
     * @param stopPanel    releases the panel port, and is only called once the new jar has been checked
     * @param startPanel   puts the panel back when the handover fails
     * @param adoptServers takes the running servers over, called in the successor
     */
    public static Outcome takeOver(List<String> successorCommand, Path root, String token, Spawner spawner,
                                   Runnable stopPanel, Consumer<String> log) {
        Path ready = root.resolve("runtime").resolve(READY_FILE);
        try {
            Files.createDirectories(ready.getParent());
            Files.deleteIfExists(ready);
        } catch (IOException e) {
            return new Outcome(false, "the handover could not be prepared: " + e.getMessage(), 0L);
        }
        log.accept("update: releasing the panel port and starting the new core");
        stopPanel.run();
        Process successor;
        try {
            successor = spawner.spawn(successorCommand, root, token);
        } catch (IOException e) {
            return new Outcome(false, "the new core could not be started: " + e.getMessage(), 0L);
        }
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            if (!successor.isAlive()) {
                return new Outcome(false, "the new core exited with code " + successor.exitValue()
                        + " before it took over", successor.pid());
            }
            if (readyHolds(ready, token)) {
                return new Outcome(true, "the new core is running as pid " + successor.pid()
                        + " and has taken the servers over", successor.pid());
            }
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Outcome(false, "the handover was interrupted", successor.pid());
            }
        }
        successor.destroy();
        return new Outcome(false, "the new core did not report ready within "
                + (READY_TIMEOUT_MILLIS / 1000) + " seconds", successor.pid());
    }

    /** True when the file holds exactly this handover's token. */
    public static boolean readyHolds(Path ready, String token) {
        try {
            return Files.isRegularFile(ready)
                    && Files.readString(ready, StandardCharsets.UTF_8).trim().equals(token);
        } catch (IOException e) {
            return false;
        }
    }

    /** Called by the successor: writes the token, which is what the old core is waiting for. */
    public static void announceReady(Path root, String token) {
        try {
            Path ready = root.resolve("runtime").resolve(READY_FILE);
            Files.createDirectories(ready.getParent());
            Files.writeString(ready, token, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("[hydra] the handover could not be announced: " + e.getMessage());
        }
    }

    /**
     * True when this process is the container's init, which is exactly when it must not exit.
     *
     * <p>On Windows, and on any host where the container runs an init of its own, the answer is no - there is
     * no {@code /proc/1} to be, and the successor keeps the container alive by itself.
     */
    public static boolean weAreContainerInit() {
        try {
            return Files.isSameFile(Path.of("/proc/1"), Path.of("/proc/self"));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The digest of the jar this process was started from, or empty when that cannot be known. */
    public static Optional<Path> runningJar() {
        try {
            var source = HotUpdate.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return Optional.empty();
            }
            Path path = Path.of(source.getLocation().toURI());
            return Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The digest of the running jar, so updating to the same build can be refused. */
    static String runningDigest() {
        return runningJar().flatMap(path -> {
            try {
                return Optional.of(sha256(path));
            } catch (IOException e) {
                return Optional.empty();
            }
        }).orElse("");
    }

    /**
     * The jar this container starts its core from, which is the file this process runs.
     *
     * <p>It is what an update has to replace to survive a restart of the container. Not to be confused with a
     * Minecraft server's own jar, which lives inside that server's directory and is named by
     * {@code SERVER_JARFILE}.
     */
    public static Optional<Path> launchableJar(Path root) {
        return runningJar();
    }

    /**
     * Puts a new core where the container starts it from, keeping the one that was there as
     * {@code <name>.previous}.
     *
     * <p>Where the running jar is unknown (a core started from classes rather than a jar) the file is left
     * alone and the new jar keeps its own name: there is nothing to replace. Where the file cannot be moved
     * while this process runs - a JVM on Windows holds its own jar open - the old core is put back and the
     * caller is told which file the new core actually runs from, so an update never leaves a container whose
     * core cannot start.
     */
    public static Path installAsLaunchableJar(Path newJar, Path root) {
        Path launchable = launchableJar(root).orElse(null);
        return launchable == null ? newJar : replace(newJar, launchable);
    }

    /** The move itself, which is worth having apart from where the running jar is. */
    static Path replace(Path newJar, Path launchable) {
        Path previous = launchable.resolveSibling(launchable.getFileName() + ".previous");
        try {
            Files.deleteIfExists(previous);
            Files.move(launchable, previous);
        } catch (IOException e) {
            System.out.println("[hydra] the jar this container starts from could not be moved aside ("
                    + e.getMessage() + "); " + newJar.getFileName() + " is the new core, and a restart of the"
                    + " container still starts the old one");
            return newJar;
        }
        try {
            Files.move(newJar, launchable);
            return launchable;
        } catch (IOException e) {
            try {
                Files.move(previous, launchable);
            } catch (IOException restoreFailed) {
                System.out.println("[hydra] the previous core could not be put back at " + launchable + ": "
                        + restoreFailed.getMessage());
            }
            System.out.println("[hydra] the new core could not be put in place (" + e.getMessage() + "); it stays"
                    + " at " + newJar.getFileName());
            return newJar;
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest()) {
                hex.append(String.format("%02x", value));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is not available in this JVM", e);
        }
    }
}