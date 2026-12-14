package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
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
 * Backups: the archive holds the server, the checksum identifies it, a locked one survives a delete,
 * and restoring cannot write outside the server.
 */
class BackupsTest {

    private Path server;
    private Path backupRoot;
    private Backups backups;

    @BeforeEach
    void setUp(@TempDir Path dir) throws IOException {
        server = dir.resolve("instances").resolve("survival");
        backupRoot = dir.resolve("backups");
        Files.createDirectories(server.resolve("world/region"));
        Files.createDirectories(server.resolve("logs"));
        Files.writeString(server.resolve("world/region/r.0.0.mca"), "region data");
        Files.writeString(server.resolve("world/level.dat"), "level");
        Files.writeString(server.resolve("server.properties"), "motd=hello");
        Files.writeString(server.resolve("logs/latest.log"), "noise");
        backups = new Backups(backupRoot);
    }

    @Test
    void aBackupHoldsTheServersFilesAndTheChecksumIdentifiesIt() throws Exception {
        Backups.Backup backup = backups.create("survival", server, "Before the update", "", false);

        assertTrue(backup.successful());
        assertEquals("Before the update", backup.name());
        assertEquals(64, backup.checksum().length());
        assertTrue(backup.bytes() > 0);
        assertTrue(backup.isComplete());
        assertTrue(Files.exists(backupRoot.resolve("survival").resolve(backup.uuid() + ".zip")));
        assertFalse(Files.exists(backupRoot.resolve("survival").resolve(backup.uuid() + ".zip.part")));
    }

    @Test
    void ignoredPatternsAreLeftOutOfTheArchive() throws Exception {
        Backups.Backup backup = backups.create("survival", server, "without logs", "*.log, world/region", false);

        List<String> entries = entriesOf(backupRoot.resolve("survival").resolve(backup.uuid() + ".zip"));

        assertTrue(entries.contains("server.properties"), entries.toString());
        assertTrue(entries.contains("world/level.dat"), entries.toString());
        assertFalse(entries.stream().anyMatch(entry -> entry.endsWith(".log")), entries.toString());
        assertFalse(entries.stream().anyMatch(entry -> entry.startsWith("world/region")), entries.toString());
    }

    /**
     * A backup that is smaller than the world it holds is the thing that makes an operator distrust the
     * whole feature, so this pins what "smaller" is allowed to mean: compression of redundant data, never a
     * file that was skipped or truncated. Random bytes cannot compress, so they must come back at full size
     * and byte for byte; a world file is redundant on purpose and is allowed to shrink.
     */
    @Test
    void everyByteOfTheWorldSurvivesAndOnlyRedundancyIsSqueezedOut() throws Exception {
        java.util.Random random = new java.util.Random(1);
        byte[] noise = new byte[128 * 1024];
        random.nextBytes(noise);
        Files.write(server.resolve("world/region/r.0.0.mca"), noise);
        Files.write(server.resolve("world.dat"), "y".repeat(128 * 1024).getBytes(StandardCharsets.UTF_8));

        Backups.Backup backup = backups.create("survival", server, "before the update", "", false);
        Path archive = backupRoot.resolve("survival").resolve(backup.uuid() + ".zip");

        assertTrue(Files.size(archive) >= noise.length,
                "128 KB of random data cannot compress, so it cannot disappear either: archive was "
                        + Files.size(archive) + " bytes");

        Path restored = server.getParent().resolve("restored");
        backups.restore("survival", backup.uuid(), restored);

        assertTrue(java.util.Arrays.equals(noise, Files.readAllBytes(restored.resolve("world/region/r.0.0.mca"))),
                "the region file comes back exactly as it went in");
        assertEquals(128 * 1024, Files.size(restored.resolve("world.dat")),
                "a compressible file comes back at its real size, not its compressed one");
        assertEquals("level", Files.readString(restored.resolve("world/level.dat")));
    }

    @Test
    void theListShowsWhatWasCreatedNewestFirst() throws Exception {
        Backups.Backup first = backups.create("survival", server, "first", "", false);
        Thread.sleep(5);
        Backups.Backup second = backups.create("survival", server, "second", "", false);

        List<Backups.Backup> listed = backups.list("survival");

        assertEquals(2, listed.size());
        assertEquals(second.uuid(), listed.get(0).uuid());
        assertEquals(first.uuid(), listed.get(1).uuid());
        assertEquals(first.checksum(), backups.find("survival", first.uuid()).orElseThrow().checksum());
    }

    @Test
    void backupsAreKeptPerServer(@TempDir Path dir) throws Exception {
        Path other = dir.resolve("instances").resolve("lobby");
        Files.createDirectories(other);
        Files.writeString(other.resolve("server.properties"), "motd=lobby");

        backups.create("survival", server, "survival", "", false);
        backups.create("lobby", other, "lobby", "", false);

        assertEquals(1, backups.list("survival").size());
        assertEquals("lobby", backups.list("lobby").get(0).name());
    }

    @Test
    void aLockedBackupCannotBeDeletedUntilItIsUnlocked() throws Exception {
        Backups.Backup backup = backups.create("survival", server, "keep me", "", true);

        IOException error = assertThrows(IOException.class, () -> backups.delete("survival", backup.uuid()));
        assertTrue(error.getMessage().contains("locked"), error.getMessage());
        assertTrue(Files.exists(backupRoot.resolve("survival").resolve(backup.uuid() + ".zip")));

        backups.setLocked("survival", backup.uuid(), false);
        backups.delete("survival", backup.uuid());

        assertFalse(Files.exists(backupRoot.resolve("survival").resolve(backup.uuid() + ".zip")));
        assertFalse(Files.exists(backupRoot.resolve("survival").resolve(backup.uuid() + ".json")));
        assertEquals(List.of(), backups.list("survival"));
    }

    @Test
    void restoringPutsTheFilesBackAsTheyWere() throws Exception {
        Backups.Backup backup = backups.create("survival", server, "before", "", false);
        Files.writeString(server.resolve("world/level.dat"), "damaged");
        Files.delete(server.resolve("server.properties"));
        Files.writeString(server.resolve("world/region/r.0.0.mca"), "also damaged");

        int restored = backups.restore("survival", backup.uuid(), server);

        assertTrue(restored >= 3, "restored " + restored + " entries");
        assertEquals("level", Files.readString(server.resolve("world/level.dat")));
        assertEquals("region data", Files.readString(server.resolve("world/region/r.0.0.mca")));
        assertEquals("motd=hello", Files.readString(server.resolve("server.properties")));
    }

    @Test
    void restoringRefusesAnArchiveThatWouldWriteOutsideTheServer(@TempDir Path dir) throws Exception {
        Files.createDirectories(backupRoot.resolve("survival"));
        Path hostile = backupRoot.resolve("survival").resolve("hostile.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(hostile))) {
            zip.putNextEntry(new ZipEntry("../escaped.txt"));
            zip.write("escaped".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Files.writeString(backupRoot.resolve("survival").resolve("hostile.json"), """
                {"uuid":"hostile","instance":"survival","name":"hostile","successful":true,"checksum":"x",
                 "bytes":10,"createdAt":1,"completedAt":2}""");

        IOException error = assertThrows(IOException.class, () -> backups.restore("survival", "hostile", server));

        assertTrue(error.getMessage().contains("outside"), error.getMessage());
        assertFalse(Files.exists(dir.resolve("instances").resolve("escaped.txt")));
    }

    @Test
    void anIncompleteBackupIsNotOfferedForRestore() throws Exception {
        Files.createDirectories(backupRoot.resolve("survival"));
        Files.writeString(backupRoot.resolve("survival").resolve("half.json"), """
                {"uuid":"half","instance":"survival","name":"half","successful":false,"checksum":"",
                 "bytes":0,"createdAt":1,"completedAt":2,"failure":"ran out of space"}""");

        Backups.Backup listed = backups.list("survival").get(0);
        assertFalse(listed.successful());
        assertEquals("ran out of space", listed.failureReason());
        IOException error = assertThrows(IOException.class, () -> backups.restore("survival", "half", server));
        assertTrue(error.getMessage().contains("did not complete"), error.getMessage());
    }

    @Test
    void aDamagedManifestCostsThatBackupAndNotTheScreen() throws Exception {
        Backups.Backup good = backups.create("survival", server, "good", "", false);
        Files.writeString(backupRoot.resolve("survival").resolve("broken.json"), "{ not json");

        List<Backups.Backup> listed = backups.list("survival");

        assertEquals(1, listed.size());
        assertEquals(good.uuid(), listed.get(0).uuid());
    }

    @Test
    void anIdentifierThatWouldClimbOutOfTheBackupDirectoryIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> backups.list("../etc"));
        assertThrows(IllegalArgumentException.class, () -> backups.find("survival", "../../secret"));
        assertThrows(IllegalArgumentException.class, () -> backups.delete("a/b", "c"));
    }

    @Test
    void deletingEveryBackupOfAServerRemovesThemAll() throws Exception {
        backups.create("survival", server, "one", "", false);
        backups.create("survival", server, "two", "", false);

        backups.deleteAll("survival");

        assertEquals(List.of(), backups.list("survival"));
        assertFalse(Files.exists(backupRoot.resolve("survival")));
    }

    @Test
    void aServerDirectoryThatIsGoneIsReportedRatherThanZippedIntoNothing(@TempDir Path dir) {
        IOException error = assertThrows(IOException.class,
                () -> backups.create("ghost", dir.resolve("missing"), "x", "", false));
        assertTrue(error.getMessage().contains("does not exist"), error.getMessage());
    }

    private static List<String> entriesOf(Path archive) throws IOException {
        List<String> entries = new java.util.ArrayList<>();
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(Files.newInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.add(entry.getName());
            }
        }
        return entries;
    }
}