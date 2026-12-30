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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Installing a core into a server that already exists: the jar arrives verified, the instance points
 * at it, and a bad download changes nothing.
 *
 * <p>The downloads here are local files, so the test proves our own logic rather than the network's
 * mood.
 */
class CoreInstallTest {

    private static Core core(Path root) {
        return new Core(root, new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, () -> List.of(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-version"), 500));
    }

    private static Software software(Path jar, String version, String checksum) {
        return new Software("paper", "Paper", version, "232", jar.getFileName().toString(),
                jar.toUri().toString(), checksum, Software.Checksum.SHA256, 0L, 21,
                List.of("-XX:+UseG1GC"), false);
    }

    @Test
    void installingDownloadsVerifiesAndPointsTheInstanceAtTheJar(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        core.create(Instance.server("survival", 25566));
        Path source = dir.resolve("paper-1.21.4-232.jar");
        Files.writeString(source, "the real bytes");
        List<String> progress = new ArrayList<>();

        core.install("survival", software(source, "1.21.4", Downloader.digest(source, "SHA-256")),
                progress::add);

        Instance instance = core.instances().get(0);
        assertEquals("paper-1.21.4-232.jar", instance.jar());
        assertEquals("21", instance.javaVersion(), "the Java the provider asks for becomes the default");
        assertEquals("paper", instance.software());
        assertEquals("1.21.4", instance.softwareVersion());
        assertEquals("the real bytes",
                Files.readString(core.instanceDirectory("survival").resolve("paper-1.21.4-232.jar")));
        assertTrue(progress.stream().anyMatch(line -> line.contains("Downloading Paper 1.21.4")));
        assertTrue(progress.get(progress.size() - 1).startsWith("Ready"), progress.toString());
        assertTrue(core(dir).instances().get(0).software().equals("paper"), "and it survives a restart");
    }

    @Test
    void finishingAnInstallKeepsNetworkChangesMadeDuringDownload(@TempDir Path dir) throws Exception {
        try (Core core = core(dir)) {
            Instance original = core.create(Instance.server("survival", 25566));
            Path jar = Files.writeString(dir.resolve("paper.jar"), "the jar");
            core.install("survival", software(jar, "1.21.4", Downloader.digest(jar, "SHA-256")), line -> {
                if (line.contains("verified and in place")) {
                    try {
                        core.update(original.withPort(25568).withAllocation(25569, "voice"));
                    } catch (CoreException e) {
                        throw new AssertionError(e);
                    }
                }
            });
            Instance installed = core.instances().get(0);
            assertEquals(25568, installed.port());
            assertEquals("voice", installed.allocations().get(0).notes());
            assertEquals("paper.jar", installed.jar());
            assertThrows(CoreException.class, () -> core.create(Instance.server("other", 25570)
                    .withAllocation(25569, "duplicate")));
        }
    }

    @Test
    void aDownloadThatFailsItsChecksumLeavesTheServerAsItWas(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        core.create(Instance.server("survival", 25566));
        Path source = dir.resolve("paper.jar");
        Files.writeString(source, "tampered");

        CoreException error = assertThrows(CoreException.class, () -> core.install("survival",
                software(source, "1.21.4", "0".repeat(64)), line -> { }));

        assertEquals(CoreException.Kind.FAILED, error.kind());
        assertTrue(error.getMessage().contains("does not match"), error.getMessage());
        assertEquals("server.jar", core.instances().get(0).jar(), "the instance still points at the old jar");
        assertFalse(Files.exists(core.instanceDirectory("survival").resolve("paper.jar")),
                "and nothing was installed");
        try (var files = Files.list(core.instanceDirectory("survival"))) {
            List<String> leftovers = files.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".part") || name.endsWith(".tmp"))
                    .toList();
            assertTrue(leftovers.isEmpty(), "no half-written file survives: " + leftovers);
        }
    }

    @Test
    void installingOverARunningServerIsRefused(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        core.create(Instance.server("survival", 25566));
        Files.writeString(core.instanceDirectory("survival").resolve("server.jar"), "jar");
        core.start("survival");
        Path source = dir.resolve("new.jar");
        Files.writeString(source, "new bytes");

        CoreException error = assertThrows(CoreException.class, () -> core.install("survival",
                software(source, "1.21.4", Downloader.digest(source, "SHA-256")), line -> { }));

        assertEquals(CoreException.Kind.CONFLICT, error.kind());
        core.stop("survival", Duration.ofSeconds(10));
    }

    @Test
    void installingIntoAServerThatDoesNotExistIsReportedAsSuch(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        Path source = dir.resolve("paper.jar");
        Files.writeString(source, "bytes");

        CoreException error = assertThrows(CoreException.class, () -> core.install("ghost",
                software(source, "1.21.4", Downloader.digest(source, "SHA-256")), line -> { }));

        assertEquals(CoreException.Kind.NOT_FOUND, error.kind());
    }

    @Test
    void theInstallHasAConsoleToReportIntoBeforeTheFirstStart(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        core.create(Instance.server("survival", 25566));
        Path source = dir.resolve("paper.jar");
        Files.writeString(source, "bytes");

        ServerRuntime runtime = core.runtimeFor("survival");
        core.install("survival", software(source, "1.21.4", Downloader.digest(source, "SHA-256")),
                line -> runtime.console().append(line));

        List<String> console = runtime.console().tail(20);
        assertTrue(console.stream().anyMatch(line -> line.contains("Downloading")), console.toString());
        assertTrue(console.stream().anyMatch(line -> line.contains("Ready")), console.toString());
    }

    @Test
    void anInstallThatCannotReachItsSourceSaysSoAndChangesNothing(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        core.create(Instance.server("survival", 25566));
        Software unreachable = new Software("paper", "Paper", "1.21.4", "232", "paper.jar",
                dir.resolve("missing.jar").toUri().toString(), "", Software.Checksum.NONE, 0, 21, List.of(), false);

        CoreException error = assertThrows(CoreException.class,
                () -> core.install("survival", unreachable, line -> { }));

        assertEquals(CoreException.Kind.FAILED, error.kind());
        assertTrue(error.getMessage().contains("download failed"), error.getMessage());
        assertEquals("server.jar", core.instances().get(0).jar());
        assertFalse(Files.exists(core.instanceDirectory("survival").resolve("paper.jar")));
    }

    @Test
    void theSoftwareRecordSurvivesAnUnrelatedSettingChange(@TempDir Path dir) throws Exception {
        Core core = core(dir);
        core.create(Instance.server("survival", 25566));
        Path source = dir.resolve("paper.jar");
        Files.writeString(source, "bytes");
        core.install("survival", software(source, "1.21.4", Downloader.digest(source, "SHA-256")), line -> { });

        core.update(core.instances().get(0).withMemoryMb(4096));

        Instance instance = core.instances().get(0);
        assertEquals(4096, instance.memoryMb());
        assertEquals("paper", instance.software());
        assertEquals("1.21.4", instance.softwareVersion());
        assertEquals("paper.jar", instance.jar());
    }

    /**
     * The install fetches the JVM the software will run on. An install is where an operator expects to wait for
     * a download and where the interface streams its progress; the first start of the server must not be the
     * request that pays for fifty megabytes of JVM.
     */
    @Test
    void installingFetchesTheJvmTheSoftwareRunsOn(@TempDir Path dir) throws Exception {
        List<String> asked = new ArrayList<>();
        Core core = Core.withJavaResolver(dir, new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", ""),
                major -> {
                    asked.add(major);
                    return Path.of("a-jvm-for-" + major);
                });
        core.create(Instance.server("survival", 25566));
        Path source = dir.resolve("paper-1.21.4-232.jar");
        Files.writeString(source, "the real bytes");
        List<String> progress = new ArrayList<>();

        core.install("survival", software(source, "1.21.4", Downloader.digest(source, "SHA-256")), progress::add);

        assertEquals(List.of("21"), asked, "the Java this software asks for, fetched where waiting is expected");
        assertTrue(progress.stream().anyMatch(line -> line.contains("Java 21 is ready")), progress.toString());
    }

    /**
     * A JVM that cannot be fetched yet does not undo the install: the jar is in place, the console says what
     * happened, and a start says the same reason rather than starting something that cannot run.
     */
    @Test
    void aJvmThatCannotBeFetchedYetLeavesTheInstallDoneAndTheReasonOnTheConsole(@TempDir Path dir) throws Exception {
        Core core = Core.withJavaResolver(dir, new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", ""),
                major -> {
                    throw new IOException("no way to reach the JVM's publisher");
                });
        core.create(Instance.server("survival", 25566));
        Path source = dir.resolve("paper-1.21.4-232.jar");
        Files.writeString(source, "the real bytes");
        List<String> progress = new ArrayList<>();

        core.install("survival", software(source, "1.21.4", Downloader.digest(source, "SHA-256")), progress::add);

        assertEquals("paper-1.21.4-232.jar", core.instances().get(0).jar(), "the jar is installed either way");
        assertTrue(progress.stream().anyMatch(line -> line.contains("Java 21 could not be fetched")),
                progress.toString());

        CoreException refused = assertThrows(CoreException.class, () -> core.start("survival"));
        assertTrue(refused.getMessage().contains("no way to reach the JVM's publisher"),
                "and a start says why it cannot run: " + refused.getMessage());
    }
}