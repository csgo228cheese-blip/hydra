package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.hydra.testing.TarFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Per-server JVMs: a Minecraft server wants exactly one Java version, and the host has exactly one.
 *
 * <p>The download is exercised against a fabricated archive rather than a real one, because what matters
 * is the sequence - ask the catalogue, verify the checksum, unpack, find the executable - and that a
 * failure at any of those steps leaves nothing behind that a later start would trust.
 */
class JavaRuntimesTest {

    private static JavaRuntimes catalog(Path volume, String answer) {
        return new JavaRuntimes(volume, url -> answer);
    }

    /** A catalogue that refuses to answer, for tests about the host or about refusals. */
    private static JavaRuntimes refusingCatalog(Path volume) {
        return new JavaRuntimes(volume, url -> {
            throw new IOException("this test has no catalogue");
        });
    }

    /** A JRE archive laid out the way Adoptium ships them, and the Adoptium answer that points at it. */
    private static String adoptiumAnswerFor(Path archive, String fileName, String checksum) throws Exception {
        return """
                [{"release_name":"jdk-17.0.2+8","binary":{"package":{"name":"%NAME%","link":"%LINK%",
                   "checksum":"%SUM%","size":%SIZE%}}}]"""
                .replace("%NAME%", fileName)
                .replace("%LINK%", archive.toUri().toString())
                .replace("%SUM%", checksum)
                .replace("%SIZE%", String.valueOf(Files.size(archive)));
    }

    /** A JRE laid out the way this platform's vendor ships one: a tar.gz for Linux, a zip for Windows. */
    private record Fixture(Path archive, String fileName) {
    }

    private static Fixture fakeJre(Path dir, String major) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        String root = "jdk-" + major + "-jre";
        String binary = windows ? "bin/java.exe" : "bin/java";
        if (windows) {
            Path zip = dir.resolve("jre.zip");
            try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
                out.putNextEntry(new java.util.zip.ZipEntry(root + "/" + binary));
                out.write("the jvm".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.closeEntry();
                out.putNextEntry(new java.util.zip.ZipEntry(root + "/release"));
                out.write(("JAVA_VERSION=\"" + major + "\"").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.closeEntry();
            }
            return new Fixture(zip, "OpenJDK" + major + "U-jre_x64_windows_hotspot.zip");
        }
        Path archive = dir.resolve("jre.tar.gz");
        TarFixtures.write(archive,
                TarFixtures.Entry.directory(root),
                TarFixtures.Entry.directory(root + "/bin"),
                TarFixtures.Entry.file(root + "/" + binary, "#!/bin/sh\nexit 0\n"),
                TarFixtures.Entry.file(root + "/release", "JAVA_VERSION=\"" + major + "\""));
        return new Fixture(archive, "OpenJDK" + major + "U-jre_x64_linux_hotspot.tar.gz");
    }

    /** On Linux the file has to be executable for the core to trust it; on Windows the name is enough. */
    private static void writeExecutable(Path file) throws IOException {
        Files.writeString(file, "#!/bin/sh\nexit 0\n");
        try {
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException e) {
            // Windows: executability comes from the extension, and this file is for a Linux layout only.
        }
    }

    @Test
    void theHostsOwnJvmIsUsedWhenItsVersionIsTheOneAskedFor(@TempDir Path volume) throws Exception {
        JavaRuntimes runtimes = refusingCatalog(volume);

        JavaRuntimes.Resolved resolved = runtimes.executableFor(JavaRuntimes.hostMajor());

        assertTrue(Files.isExecutable(resolved.executable()), resolved.executable().toString());
        assertTrue(resolved.executable().toString().contains("java"), resolved.executable().toString());
        assertTrue(resolved.origin().contains("running on"), resolved.origin());
        assertFalse(Files.exists(runtimes.directoryFor(JavaRuntimes.hostMajor())),
                "nothing was provisioned for a version the host already has");
    }

    @Test
    void aVersionTheHostDoesNotHaveIsFetchedUnpackedAndRemembered(@TempDir Path volume) throws Exception {
        Fixture fixture = fakeJre(volume, "17");
        String checksum = Downloader.digest(fixture.archive(), "SHA-256");
        JavaRuntimes runtimes = catalog(volume,
                adoptiumAnswerFor(fixture.archive(), fixture.fileName(), checksum));

        JavaRuntimes.Resolved resolved = runtimes.provision("17", null);

        assertTrue(Files.isRegularFile(resolved.executable()), resolved.executable().toString());
        assertTrue(resolved.executable().getFileName().toString().startsWith("java"),
                "java on Linux, java.exe on Windows: " + resolved.executable());
        assertTrue(Files.readString(resolved.executable().getParent().getParent().resolve("release")).contains("17"));
        assertTrue(resolved.origin().contains("Adoptium"), resolved.origin());
        assertFalse(Files.exists(volume.resolve("runtime").resolve("jre").resolve(fixture.fileName())),
                "the archive is not kept");

        // The second start must not download again: it finds what the first one left.
        JavaRuntimes relaunched = refusingCatalog(volume);
        assertTrue(Files.isRegularFile(relaunched.executableFor("17").executable()));
    }

    /**
     * The interface asks for the same JVM from several requests at once. Each of them starting its own
     * fifty-megabyte download was the bug this pins: they streamed into one archive file, overwrote each
     * other's bytes, and none of them passed its checksum - so the JVM was never provisioned at all.
     */
    @Test
    void theSameJvmAskedForBySeveralCallersAtOnceIsFetchedOnce(@TempDir Path volume) throws Exception {
        Fixture fixture = fakeJre(volume, "17");
        String answer = adoptiumAnswerFor(fixture.archive(), fixture.fileName(),
                Downloader.digest(fixture.archive(), "SHA-256"));
        AtomicInteger catalogueAsks = new AtomicInteger();
        JavaRuntimes runtimes = new JavaRuntimes(volume, url -> {
            catalogueAsks.incrementAndGet();
            return answer;
        });

        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<Path>> answers = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                answers.add(callers.submit(() -> runtimes.executableFor("17").executable()));
            }
            Set<Path> handed = new HashSet<>();
            for (Future<Path> completed : answers) {
                Path executable = completed.get(60, TimeUnit.SECONDS);
                assertTrue(Files.isRegularFile(executable), executable.toString());
                handed.add(executable);
            }
            assertEquals(1, handed.size(), "every caller is handed the same JVM: " + handed);
        } finally {
            callers.shutdownNow();
        }
        assertEquals(1, catalogueAsks.get(), "the catalogue is asked once, not once per caller");
    }

    /**
     * Asking what is already there must never be the thing that fetches it: a page that only prints the
     * command line goes through this, and a page view that downloads fifty megabytes is a page view that
     * times out.
     */
    @Test
    void askingWhatIsAlreadyProvisionedNeverDownloads(@TempDir Path volume) throws Exception {
        String absent = JavaRuntimes.SUPPORTED.stream()
                .filter(major -> !major.equals(JavaRuntimes.hostMajor()))
                .findFirst()
                .orElseThrow();

        assertNull(refusingCatalog(volume).existingFor(absent),
                "nothing is provisioned, so there is nothing to report and nothing to fetch");

        Fixture fixture = fakeJre(volume, absent);
        JavaRuntimes fetching = catalog(volume, adoptiumAnswerFor(fixture.archive(), fixture.fileName(),
                Downloader.digest(fixture.archive(), "SHA-256")));
        Path provisioned = fetching.executableFor(absent).executable();

        assertEquals(provisioned, fetching.existingFor(absent).executable(),
                "once it is here, the caller that only displays is given it");
    }

    @Test
    void aChecksumThatDoesNotMatchLeavesNoJvmBehind(@TempDir Path volume) throws Exception {
        Fixture fixture = fakeJre(volume, "17");
        JavaRuntimes runtimes = catalog(volume, adoptiumAnswerFor(fixture.archive(), fixture.fileName(),
                "0".repeat(64)));

        assertThrows(IOException.class, () -> runtimes.provision("17", null));

        assertFalse(Files.exists(runtimes.directoryFor("17")),
                "a JVM that failed its checksum must not look provisioned");
    }

    @Test
    void theCataloguesAnswerIsReadIncludingTheChecksumAndArchiveType(@TempDir Path volume) throws Exception {
        Fixture fixture = fakeJre(volume, "17");
        JavaRuntimes runtimes = catalog(volume, adoptiumAnswerFor(fixture.archive(), fixture.fileName(), "abc123"));

        JavaRuntimes.Build build = runtimes.available("17").orElseThrow();

        assertEquals(fixture.fileName(), build.fileName());
        assertEquals(fixture.archive().toUri().toString(), build.url());
        assertEquals("abc123", build.sha256());
        assertEquals("jdk-17.0.2+8", build.releaseName());
        assertEquals(fixture.fileName().endsWith(".zip") ? "zip" : "tar.gz", build.archiveType());
    }

    @Test
    void aWindowsBuildIsUnpackedAsAZip(@TempDir Path volume) throws Exception {
        String originalOs = System.getProperty("os.name");
        Path archive = volume.resolve("jre.zip");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("jdk-21-jre/bin/java.exe"));
            zip.write("the jvm".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        try {
            System.setProperty("os.name", "Windows 11");
            JavaRuntimes runtimes = catalog(volume, adoptiumAnswerFor(archive,
                    "OpenJDK21U-jre_x64_windows_hotspot_21.0.2_13.zip", Downloader.digest(archive, "SHA-256")));

            assertEquals("zip", runtimes.available("21").orElseThrow().archiveType());
            JavaRuntimes.Resolved resolved = runtimes.provision("21", null);

            assertEquals("java.exe", resolved.executable().getFileName().toString());
        } finally {
            System.setProperty("os.name", originalOs);
        }
    }

    @Test
    void aJavaVersionStringIsReadTheWayTheVendorsWriteIt() {
        assertEquals("8", JavaRuntimes.majorOf("1.8.0_412"));
        assertEquals("17", JavaRuntimes.majorOf("17.0.2"));
        assertEquals("21", JavaRuntimes.majorOf("21.0.13.1+2"));
        assertEquals("25", JavaRuntimes.majorOf("25.0.5.1"));
        assertEquals("", JavaRuntimes.majorOf(""));
        assertEquals("", JavaRuntimes.majorOf(null));
    }

    @Test
    void whatIsProvisionedIsListedUnderTheVolumeSoItSurvivesARestart(@TempDir Path volume) {
        JavaRuntimes runtimes = refusingCatalog(volume);
        Path expected = volume.resolve("runtime").resolve("jre").resolve("17").toAbsolutePath();

        assertEquals(expected, runtimes.directoryFor("17").toAbsolutePath());
        assertEquals(expected, runtimes.directoryFor(" 17 ").toAbsolutePath());
    }

    @Test
    void everyVersionAHostPlausiblyNeedsIsProvisioned() {
        assertTrue(JavaRuntimes.SUPPORTED.containsAll(java.util.List.of("8", "11", "17", "21", "25")),
                "the LTS lines Minecraft and the previous core's records use: " + JavaRuntimes.SUPPORTED);
        assertTrue(JavaRuntimes.SUPPORTED.stream().allMatch(version -> version.matches("\\d+")));
        for (String nonLts : java.util.List.of("22", "23", "24")) {
            assertFalse(JavaRuntimes.SUPPORTED.contains(nonLts),
                    "no Minecraft version ever required Java " + nonLts + ": claiming it is supported is not"
                            + " true, and a version nobody needs is noise in the banner");
        }
    }

    @Test
    void aVersionThisCoreDoesNotProvisionIsRefusedByName(@TempDir Path volume) {
        JavaRuntimes runtimes = refusingCatalog(volume);

        for (String notOurs : new String[]{"24", "22", "26", "7", "banana", ""}) {
            IOException error = assertThrows(IOException.class, () -> runtimes.executableFor(notOurs),
                    "must refuse Java <" + notOurs + ">");
            assertTrue(error.getMessage().contains("17") || error.getMessage().contains("banana")
                            || error.getMessage().contains("java"),
                    "the refusal has to say something: " + error.getMessage());
        }
        assertThrows(IOException.class, () -> runtimes.provision("24", null),
                "and it is refused when provisioning too, not only when asking for an executable");
    }

    @Test
    void theRefusalNamesEveryVersionWeDoProvide() {
        String message = JavaRuntimes.refusal("24");

        for (String supported : JavaRuntimes.SUPPORTED) {
            assertTrue(message.contains(supported), "the message must name " + supported + ": " + message);
        }
        assertTrue(message.contains("24"), message);
    }

    @Test
    void aProvisionedDirectoryWithoutAnExecutableIsNotTrusted(@TempDir Path volume) throws Exception {
        JavaRuntimes runtimes = refusingCatalog(volume);
        Path bin = runtimes.directoryFor("17").resolve("jdk-17-jre").resolve("bin");
        Files.createDirectories(bin);
        Files.writeString(runtimes.directoryFor("17").resolve("jdk-17-jre").resolve("release"), "JAVA_VERSION=\"17\"");

        // The host's own JVM is not 17 in this test's JVM, so without a bin/java this must try (and fail) to
        // provision rather than hand back a directory that cannot run anything.
        if (JavaRuntimes.hostMajor().equals("17")) {
            assertTrue(Files.isRegularFile(runtimes.executableFor("17").executable()));
        } else {
            assertThrows(IOException.class, () -> runtimes.executableFor("17"));
        }
    }
}