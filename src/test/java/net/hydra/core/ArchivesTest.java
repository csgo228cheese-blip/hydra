package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import net.hydra.testing.TarFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unpacking an archive from the internet, which is what a JRE download is.
 *
 * <p>The interesting parts are not the happy path: it is the entry whose size is not a multiple of the
 * block, and the entry named {@code ../} that would otherwise write outside the directory we chose.
 */
class ArchivesTest {

    @Test
    void aTarGzIsUnpackedWithItsContentsIntact(@TempDir Path dir) throws Exception {
        // A 700-byte file spans two blocks, which is where a naive reader loses its place.
        String java = "j".repeat(700);
        Path archive = TarFixtures.write(dir.resolve("jre.tar.gz"),
                TarFixtures.Entry.directory("jdk-17-jre"),
                TarFixtures.Entry.file("jdk-17-jre/release", "JAVA_VERSION=\"17.0.2\""),
                TarFixtures.Entry.directory("jdk-17-jre/bin"),
                TarFixtures.Entry.file("jdk-17-jre/bin/java", java));

        Path top = TarGz.extract(archive, dir.resolve("out"));

        assertEquals(dir.resolve("out").resolve("jdk-17-jre"), top);
        assertEquals(java, Files.readString(top.resolve("bin/java")));
        assertTrue(Files.readString(top.resolve("release")).contains("17.0.2"));
    }

    @Test
    void aTarEntryThatClimbsOutOfTheTargetIsRefused(@TempDir Path dir) throws Exception {
        Path archive = TarFixtures.write(dir.resolve("evil.tar.gz"),
                TarFixtures.Entry.file("../escaped.txt", "you should not be reading this"));

        assertThrows(IOException.class, () -> TarGz.extract(archive, dir.resolve("out")));
        assertFalse(Files.exists(dir.resolve("escaped.txt")), "nothing may be written outside the target");
    }

    @Test
    void aTarWithSeveralTopLevelEntriesReportsNoSingleDirectory(@TempDir Path dir) throws Exception {
        Path archive = TarFixtures.write(dir.resolve("flat.tar.gz"),
                TarFixtures.Entry.file("first.txt", "a"),
                TarFixtures.Entry.file("second.txt", "b"));

        assertNull(TarGz.extract(archive, dir.resolve("out")), "callers need to know there was no single root");
        assertTrue(Files.isRegularFile(dir.resolve("out").resolve("first.txt")));
    }

    @Test
    void aZipIsUnpackedWithItsContentsIntact(@TempDir Path dir) throws Exception {
        Path archive = dir.resolve("jre.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("jdk-21-jre/"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("jdk-21-jre/bin/"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("jdk-21-jre/bin/java.exe"));
            zip.write("the jvm".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        Path top = ZipArchives.extract(archive, dir.resolve("out"));

        assertEquals(dir.resolve("out").resolve("jdk-21-jre"), top);
        assertEquals("the jvm", Files.readString(top.resolve("bin/java.exe")));
    }

    @Test
    void aZipEntryThatClimbsOutOfTheTargetIsRefused(@TempDir Path dir) throws Exception {
        Path archive = dir.resolve("evil.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("../../escaped.txt"));
            zip.write("no".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        assertThrows(IOException.class, () -> ZipArchives.extract(archive, dir.resolve("out")));
        assertFalse(Files.exists(dir.getParent().resolve("escaped.txt")));
    }
}