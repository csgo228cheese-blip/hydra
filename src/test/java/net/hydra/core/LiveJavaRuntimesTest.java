package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real thing: a JRE that the host does not have, fetched from Adoptium, verified, unpacked into the
 * volume and actually run.
 *
 * <p>Tagged {@code live}: it downloads tens of megabytes. The point is that it does not merely unpack - it
 * executes the binary it found, because a JVM that is in place but not runnable is worth nothing.
 */
@Tag("live")
class LiveJavaRuntimesTest {

    private static String runVersion(Path jvm) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(jvm.toString(), "-version").redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        process.waitFor();
        return output;
    }

    @Test
    void javaSeventeenIsFetchedUnpackedAndRuns(@TempDir Path volume) throws Exception {
        JavaRuntimes runtimes = JavaRuntimes.overHttp(volume);

        JavaRuntimes.Build build = runtimes.available("17").orElseThrow();
        System.out.println("[live] Adoptium offers " + build.releaseName() + " (" + build.fileName() + ", "
                + (build.size() / (1024 * 1024)) + " MB, sha256 " + build.sha256() + ")");

        JavaRuntimes.Resolved resolved = runtimes.provision("17", bytes ->
                System.out.println("[live] downloaded " + (bytes / (1024 * 1024)) + " MB"));
        System.out.println("[live] jvm at " + resolved.executable() + " (" + resolved.origin() + ")");

        assertTrue(Files.isExecutable(resolved.executable()));
        String version = runVersion(resolved.executable());
        System.out.println("[live] " + version.lines().findFirst().orElse(""));
        assertTrue(version.contains("17."), "the binary must be Java 17: " + version);

        // And the second call finds it instead of fetching again.
        JavaRuntimes relaunched = JavaRuntimes.overHttp(volume);
        assertEquals(resolved.executable(), relaunched.executableFor("17").executable());
    }

    @Test
    void javaEightIsAvailableTooBecauseOlderServersNeedIt(@TempDir Path volume) throws Exception {
        JavaRuntimes runtimes = JavaRuntimes.overHttp(volume);

        JavaRuntimes.Build build = runtimes.available("8").orElseThrow();

        System.out.println("[live] Java 8: " + build.releaseName() + " (" + build.fileName() + ")");
        assertTrue(build.fileName().contains("8"), build.fileName());
        assertTrue(build.sha256().length() == 64, "every build carries a checksum: " + build.sha256());
        for (String major : List.of("17", "21", "25")) {
            assertTrue(runtimes.available(major).isPresent(), "Java " + major + " must be offered");
        }
    }
}