package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real thing: Forge and NeoForge are fetched from their own services and installed by their own
 * installers, over the network, taking minutes. Excluded from the normal suite (tagged {@code live})
 * because a run proves the internet's mood as much as our code - run it on purpose, after changing
 * anything about installers.
 *
 * <p>What it pins is the part that cannot be unit-tested: that the coordinate we build is a real
 * artefact, that the installer accepts our command line, and that the arguments file it writes can
 * actually start a server that reaches its own mod loading.
 */
@Tag("live")
class LiveForgeInstallTest {

    private static Path java() {
        return Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
    }

    @Test
    void forgeIsFetchedInstalledAndItsArgumentsFileStartsAServer(@TempDir Path root) throws Exception {
        installAndStartAServer(root, "forge", "1.20.1", "forge");
    }

    @Test
    void neoforgeIsFetchedInstalledAndItsArgumentsFileStartsAServer(@TempDir Path root) throws Exception {
        installAndStartAServer(root, "neoforge", "1.21.1", "neoforge");
    }

    private void installAndStartAServer(Path root, String provider, String minecraft, String expectedMarker)
            throws Exception {
        SoftwareCatalog catalog = SoftwareCatalog.overHttp();
        Software software = catalog.resolve(provider, minecraft, null);
        System.out.println("[live] resolved: " + software);
        assertTrue(software.installerRequired(), provider + " is installed by a program");
        assertTrue(software.isVerifiable(), provider + " publishes a digest next to its installer");

        try (Core core = new Core(root, new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", ""),
                (instance, directory) -> new SubprocessRuntime(instance, directory, () -> List.of("unused"), 100),
                java())) {
            core.create(Instance.server("modded", 25566));
            core.install("modded", software, line -> System.out.println("[live] install: " + line));

            Instance after = core.instances().get(0);
            System.out.println("[live] launch mode " + after.launchMode() + ", args " + after.argsFile());
            assertEquals(LaunchMode.ARGS_FILE, after.launchMode(),
                    "a jar launch would have nothing to run for " + provider);
            assertTrue(Files.isRegularFile(core.instanceDirectory("modded").resolve(after.argsFile())),
                    "the installer's arguments file must exist");

            // The server runs until it is told to stop, so "it finished" is not the test: the supervisor
            // starts it, we wait for evidence that the loader itself is loading, and then we stop it.
            List<String> console = new CopyOnWriteArrayList<>();
            try (SubprocessRuntime runtime = SubprocessRuntime.of(after, core.instanceDirectory("modded"), java())) {
                runtime.start();
                ConsoleBuffer.Subscription subscription = runtime.console().subscribe(4_000);
                long deadline = System.currentTimeMillis() + 300_000;
                while (System.currentTimeMillis() < deadline) {
                    String line = subscription.poll(2_000);
                    if (line == null) {
                        continue;
                    }
                    console.add(line);
                    if (line.contains("Could not find or load main class")
                            || line.toLowerCase().contains(expectedMarker + " mod loading")) {
                        break;
                    }
                }
                System.out.println("[live] console, " + console.size() + " lines, showing 25:");
                console.stream().limit(25).forEach(line -> System.out.println("[live]   " + line));
                runtime.kill();
            }

            assertTrue(console.stream().noneMatch(line -> line.contains("Could not find or load main class")),
                    "the arguments file has to lead somewhere: " + console);
            assertTrue(console.stream().anyMatch(line -> line.toLowerCase().contains(expectedMarker)),
                    "starting from the arguments file has to reach " + expectedMarker + ", not an empty process");
        }
    }
}