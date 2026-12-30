package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Installing a core that is not a jar with a main class.
 *
 * <p>Forge and NeoForge install by running a program that writes an arguments file, so "downloaded" is
 * not "installed" and "the installer said nothing" is not success. The runner is injected: the real
 * ProcessRunner is tested against real processes elsewhere, and what matters here is that the installer
 * is run the right way and that its verdict is believed.
 */
class InstallerInstallTest {

    private static CoreConfig config() {
        return new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", "");
    }

    private static Core core(Path root, Path java, Core.InstallerRunner runner) {
        Core.JavaResolver resolver = major -> java;
        return new Core(root, config(),
                (instance, directory) -> new SubprocessRuntime(instance, directory, () -> List.of("unused"), 100),
                resolver, runner);
    }

    /** A stand-in installer file, checksummed the way a provider would checksum it. */
    private static Software installerSoftware(Path root) throws IOException {
        Path installer = root.resolve("forge-installer.jar");
        Files.writeString(installer, "the installer bytes");
        return new Software("forge", "Forge", "1.20.1", "47.4.0", "forge-installer.jar",
                installer.toUri().toString(), Downloader.digest(installer, "SHA-256"),
                Software.Checksum.SHA256, 0L, 17, List.of(), true);
    }

    @Test
    void anInstallerCoreIsInstalledByRunningItAndIsThenLaunchedFromItsArgumentsFile(@TempDir Path root)
            throws Exception {
        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> {
            List<String> argsFile = new ArrayList<>(List.of("libraries", "net", "minecraftforge", "forge",
                    "1.20.1-47.4.0", "unix_args.txt"));
            Path target = directory.resolve(String.join("/", argsFile));
            Files.createDirectories(target.getParent());
            Files.writeString(target, "-cp something net.minecraftforge.bootstrap.ForgeBootstrap --nogui");
            output.accept("the installer says hello");
            return 0;
        })) {
            Software software = installerSoftware(root);
            core.create(Instance.server("modded", 25566));
            List<String> progress = new CopyOnWriteArrayList<>();

            core.install("modded", software, progress::add);

            Instance after = core.instances().get(0);
            assertEquals(LaunchMode.ARGS_FILE, after.launchMode(), "a jar launch would have nothing to run");
            assertEquals("libraries/net/minecraftforge/forge/1.20.1-47.4.0/unix_args.txt", after.argsFile(),
                    "the file the installer wrote, as a path the child JVM can resolve from its directory");
            assertEquals("forge", after.software());
            assertEquals("1.20.1", after.softwareVersion());
            assertEquals("17", after.javaVersion(), "Forge 1.20.1 runs on Java 17");
            assertTrue(progress.stream().anyMatch(line -> line.contains("the installer says hello")),
                    "the installer's own output must reach the console: " + progress);
            assertTrue(progress.stream().anyMatch(line -> line.contains("Started from")), progress.toString());
        }
    }

    @Test
    void olderForgeRunsTheInstalledJarInsteadOfLookingForArguments(@TempDir Path root) throws Exception {
        String jar = "forge-1.16.5-36.2.42.jar";
        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> {
            Files.writeString(directory.resolve("minecraft_server.1.16.5.jar"), "vanilla");
            Files.writeString(directory.resolve(jar), "forge");
            return 0;
        })) {
            Software fixture = installerSoftware(root);
            Software legacy = new Software("forge", "Forge", "1.16.5", "36.2.42", fixture.fileName(),
                    fixture.url(), fixture.checksum(), fixture.checksumAlgorithm(), 0L, 8, List.of(), true);
            core.create(Instance.server("legacy", 25566));
            core.install("legacy", legacy, line -> { });
            Instance installed = core.instances().get(0);
            assertEquals(LaunchMode.JAR, installed.launchMode());
            assertEquals(jar, installed.jar());
            assertEquals("8", installed.javaVersion());
        }
    }

    @Test
    void theInstallerIsRunWithInstallServerAndOurJvm(@TempDir Path root) throws Exception {
        List<List<String>> commands = new CopyOnWriteArrayList<>();
        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> {
            commands.add(command);
            return 1;
        })) {
            core.create(Instance.server("modded", 25566));

            assertThrows(CoreException.class, () -> core.install("modded", installerSoftware(root), line -> { }));
        }

        assertEquals(List.of(List.of("my-java", "-jar", "forge-installer.jar", "--installServer")), commands,
                "the installer is a program we launch, with the flag that makes it unpack a server");
    }

    @Test
    void anInstallerThatFailedLeavesTheServerAsItWas(@TempDir Path root) throws Exception {
        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> 3)) {
            core.create(Instance.server("modded", 25566));

            CoreException error = assertThrows(CoreException.class,
                    () -> core.install("modded", installerSoftware(root), line -> { }));

            assertEquals(CoreException.Kind.FAILED, error.kind());
            assertTrue(error.getMessage().contains("code 3"), error.getMessage());
            Instance after = core.instances().get(0);
            assertEquals(LaunchMode.JAR, after.launchMode(),
                    "a server that was never told how to start must stay unusable rather than half-configured");
            assertEquals("", after.software());
        }
    }

    @Test
    void anInstallerThatWroteNoArgumentsFileIsRefusedRatherThanStartedWithNothing(@TempDir Path root)
            throws Exception {
        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> 0)) {
            core.create(Instance.server("modded", 25566));

            CoreException error = assertThrows(CoreException.class,
                    () -> core.install("modded", installerSoftware(root), line -> { }));

            assertTrue(error.getMessage().contains("arguments file"), error.getMessage());
            assertEquals(LaunchMode.JAR, core.instances().get(0).launchMode());
        }
    }

    @Test
    void anInstallerWithoutAJvmIsRefusedInsteadOfRunningNothing(@TempDir Path root) throws Exception {
        try (Core core = core(root, null, (command, directory, timeout, output) -> 0)) {
            core.create(Instance.server("modded", 25566));

            CoreException error = assertThrows(CoreException.class,
                    () -> core.install("modded", installerSoftware(root), line -> { }));

            assertTrue(error.getMessage().contains("JVM"), error.getMessage());
        }
    }

    @Test
    void anInstallerThatCannotBeStartedIsReportedAsTheInstallersFault(@TempDir Path root) throws Exception {
        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> {
            throw new IOException("the JVM refused to start");
        })) {
            core.create(Instance.server("modded", 25566));

            CoreException error = assertThrows(CoreException.class,
                    () -> core.install("modded", installerSoftware(root), line -> { }));

            assertTrue(error.getMessage().contains("the JVM refused to start"), error.getMessage());
        }
    }

    @Test
    void aJarCoreIsStillInstalledByCopyingTheFile(@TempDir Path root) throws Exception {
        Path jar = root.resolve("fixture-paper.jar");
        Files.writeString(jar, "the paper bytes");
        Software software = new Software("paper", "Paper", "1.21.4", "232", "paper-1.21.4-232.jar",
                jar.toUri().toString(), Downloader.digest(jar, "SHA-256"), Software.Checksum.SHA256, 15L, 21,
                List.of(), false);

        try (Core core = core(root, Path.of("my-java"), (command, directory, timeout, output) -> {
            throw new AssertionError("a jar core must not run an installer");
        })) {
            core.create(Instance.server("survival", 25566));

            core.install("survival", software, line -> { });

            Instance after = core.instances().get(0);
            assertEquals(LaunchMode.JAR, after.launchMode());
            assertEquals("paper-1.21.4-232.jar", after.jar());
            assertEquals("21", after.javaVersion());
            assertEquals("paper", after.software());
        }
    }
}