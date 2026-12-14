package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The file manager's security boundary. Every test here is an attempt to reach a file that is not
 * this server's, because that is the failure that matters - not a missing feature.
 */
class InstanceFilesTest {

    private Path server;
    private InstanceFiles files;

    @BeforeEach
    void setUp(@TempDir Path dir) throws IOException {
        server = dir.resolve("instances").resolve("survival");
        Files.createDirectories(server);
        files = new InstanceFiles(server);
    }

    @Test
    void theListingShowsDirectoriesFirstThenFiles() throws IOException {
        Files.createDirectories(server.resolve("world"));
        Files.writeString(server.resolve("server.properties"), "motd=hi");
        Files.writeString(server.resolve("server.jar"), "jar");
        Files.writeString(server.resolve("b.txt"), "b");

        List<InstanceFiles.Entry> entries = files.list("/");

        assertEquals(List.of("world", "b.txt", "server.jar", "server.properties"),
                entries.stream().map(InstanceFiles.Entry::name).toList());
        assertEquals(InstanceFiles.Kind.DIRECTORY, entries.get(0).kind());
        assertTrue(entries.get(0).mode().startsWith("d"));
        assertTrue(entries.get(2).mode().startsWith("-"));
        assertEquals("application/java-archive", entries.get(2).mimeType());
        assertEquals("inode/directory", entries.get(0).mimeType());
        assertTrue(entries.get(2).path().endsWith("/server.jar"));
    }

    @Test
    void aListingOfADirectoryInsideTheServerWorks(@TempDir Path dir) throws IOException {
        Files.createDirectories(server.resolve("plugins"));
        Files.writeString(server.resolve("plugins").resolve("a.jar"), "jar");

        List<InstanceFiles.Entry> entries = files.list("/plugins/");

        assertEquals(List.of("a.jar"), entries.stream().map(InstanceFiles.Entry::name).toList());
        assertEquals("/plugins/a.jar", entries.get(0).path());
    }

    @Test
    void everyPathThatTriesToLeaveTheServerIsRefused() {
        for (String hostile : List.of("/../etc/passwd", "/..", "..", "/world/../../etc/passwd", "\\..\\windows",
                "/%2e%2e/etc", "/a/../../b", "/\u0000", "/../")) {
            assertThrows(IOException.class, () -> files.list(hostile), "must refuse: " + hostile);
        }
    }

    @Test
    void anAbsolutePathOutsideTheServerIsRefused() throws IOException {
        Files.writeString(server.resolve("inside.txt"), "safe");

        assertThrows(IOException.class, () -> files.readText("/etc/passwd"));
        assertThrows(IOException.class, () -> files.readText("/inside.txt/../../outside.txt"));
        assertEquals("safe", files.readText("/inside.txt"));
    }

    @Test
    void aLinkIsReportedButNeverFollowed(@TempDir Path dir) throws IOException {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "the host's secret");
        Path link = server.resolve("escape.txt");
        try {
            Files.createSymbolicLink(link, secret);
        } catch (UnsupportedOperationException | IOException e) {
            return; // the platform does not allow creating links; nothing to prove here
        }

        InstanceFiles.Entry entry = files.list("/").stream()
                .filter(e -> e.name().equals("escape.txt")).findFirst().orElseThrow();
        assertEquals(InstanceFiles.Kind.SYMLINK, entry.kind());
        assertThrows(IOException.class, () -> files.readText("/escape.txt"),
                "reading through a link would hand out the host's files");
        assertThrows(IOException.class, () -> files.writeText("/escape.txt", "overwritten"),
                "writing through a link would overwrite the host's files");
    }

    @Test
    void deletingALinkRemovesTheLinkAndNotItsTarget(@TempDir Path dir) throws IOException {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "keep me");
        try {
            Files.createSymbolicLink(server.resolve("escape.txt"), secret);
        } catch (UnsupportedOperationException | IOException e) {
            return;
        }

        files.delete("/", List.of("escape.txt"));

        assertFalse(Files.exists(server.resolve("escape.txt"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(secret), "the file the link pointed at must survive");
    }

    @Test
    void textRoundTripsAndOversizedFilesAreRefused() throws IOException {
        files.writeText("/config/motd.txt", "hello\nworld");

        assertEquals("hello\nworld", files.readText("/config/motd.txt"));
    }

    @Test
    void aFileTooLargeForTheEditorIsRefused() throws IOException {
        Path big = server.resolve("big.log");
        try (OutputStream out = Files.newOutputStream(big)) {
            byte[] chunk = new byte[1024 * 1024];
            for (int i = 0; i < 5; i++) {
                out.write(chunk);
            }
        }

        IOException error = assertThrows(IOException.class, () -> files.readText("/big.log"));
        assertTrue(error.getMessage().contains("bytes"), error.getMessage());
    }

    @Test
    void aFolderNameMustBeASingleEntry() throws IOException {
        InstanceFiles.Entry created = files.createDirectory("/", "world_nether");

        assertTrue(Files.isDirectory(server.resolve("world_nether")));
        assertEquals("world_nether", created.name());
        assertEquals(InstanceFiles.Kind.DIRECTORY, created.kind());
        for (String hostile : List.of("..", "a/b", "../escape", "", "   ", "\u0000")) {
            assertThrows(IOException.class, () -> files.createDirectory("/", hostile), "must refuse: <" + hostile + ">");
        }
        assertThrows(IOException.class, () -> files.createDirectory("/", "world_nether"),
                "an existing name must not be silently replaced");
    }

    @Test
    void renamingMovesInsideTheServerOnly() throws IOException {
        Files.writeString(server.resolve("old.txt"), "x");

        files.rename("/", "old.txt", "new.txt");

        assertFalse(Files.exists(server.resolve("old.txt")));
        assertEquals("x", Files.readString(server.resolve("new.txt")));
        assertThrows(IOException.class, () -> files.rename("/", "new.txt", "../escaped.txt"));
    }

    @Test
    void copyingMakesASiblingCopyWithAnIncreasingSuffix() throws IOException {
        Files.writeString(server.resolve("server.jar"), "jar");

        InstanceFiles.Entry first = files.copy("/server.jar");
        InstanceFiles.Entry second = files.copy("/server.jar");

        assertEquals("server copy.jar", first.name());
        assertEquals("server copy (2).jar", second.name());
        assertEquals("jar", Files.readString(server.resolve("server copy.jar")));
    }

    @Test
    void deletingRemovesDirectoriesAndRefusesToDeleteTheServerItself() throws IOException {
        Files.createDirectories(server.resolve("world/region"));
        Files.writeString(server.resolve("world/region/r.0.0.mca"), "data");
        Files.writeString(server.resolve("logs.txt"), "log");

        files.delete("/", List.of("world"));
        files.delete("/", List.of("logs.txt"));

        assertFalse(Files.exists(server.resolve("world")));
        assertFalse(Files.exists(server.resolve("logs.txt")));
        assertThrows(IOException.class, () -> files.delete("/", List.of("")));
        assertThrows(IOException.class, () -> files.delete("/", List.of("..")));
    }

    @Test
    void compressAndDecompressRoundTripThroughZip() throws IOException {
        Files.createDirectories(server.resolve("world/region"));
        Files.writeString(server.resolve("world/region/r.0.0.mca"), "region data");
        Files.writeString(server.resolve("world/level.dat"), "level");

        InstanceFiles.Entry archive = files.compress("/", List.of("world"));
        assertEquals("world.zip", archive.name());
        assertEquals("application/zip", archive.mimeType());

        files.delete("/", List.of("world"));
        files.decompress("/", "world.zip");

        assertEquals("region data", Files.readString(server.resolve("world/region/r.0.0.mca")));
        assertEquals("level", Files.readString(server.resolve("world/level.dat")));
    }

    @Test
    void anArchiveThatWouldWriteOutsideTheServerIsRefused() throws IOException {
        Path hostile = server.resolve("hostile.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(hostile))) {
            zip.putNextEntry(new ZipEntry("../../escaped.txt"));
            zip.write("escaped".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        IOException error = assertThrows(IOException.class, () -> files.decompress("/", "hostile.zip"));

        assertTrue(error.getMessage().contains("outside"), error.getMessage());
        assertFalse(Files.exists(server.getParent().getParent().resolve("escaped.txt")),
                "nothing may be written outside the server directory");
        assertFalse(Files.exists(server.resolve("../../escaped.txt")));
    }

    @Test
    void aModeThatIsNotOctalIsRefusedAndAValidOneIsAccepted() throws IOException {
        Files.writeString(server.resolve("script.sh"), "#!/bin/sh");

        assertThrows(IOException.class, () -> files.chmod("/", "script.sh", "rwx"));
        assertThrows(IOException.class, () -> files.chmod("/", "script.sh", "999"));
        files.chmod("/", "script.sh", "755");
        files.chmod("/", "script.sh", "0644");
    }

    @Test
    void aDirectoryThatDoesNotExistIsReportedAsSuch() {
        IOException error = assertThrows(IOException.class, () -> files.list("/nope"));
        assertTrue(error.getMessage().contains("no such file"), error.getMessage());
    }

    @Test
    void theArchiveTypeIsRecognisedByExtension() {
        assertTrue(InstanceFiles.isZipArchive("world.zip"));
        assertTrue(InstanceFiles.isZipArchive("WORLD.ZIP"));
        assertFalse(InstanceFiles.isZipArchive("world.tar.gz"));
    }
}