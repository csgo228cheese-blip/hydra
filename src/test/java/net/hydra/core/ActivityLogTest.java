package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The audit trail: who did what, still there after a restart, and never able to take the panel down
 * with it.
 */
class ActivityLogTest {

    private static final ActivityLog.Actor OWNER =
            new ActivityLog.Actor("u1", "operator", "operator@example.com", "10.0.0.5", false);

    private static ActivityLog log(Path dir) {
        return new ActivityLog(dir.resolve("runtime").resolve("activity.jsonl"));
    }

    @Test
    void anActionIsRecordedWithWhoWhatWhereAndWhen(@TempDir Path dir) throws IOException {
        ActivityLog log = log(dir);

        ActivityLog.Entry entry = log.record("server:power.start", "Started the server", OWNER, "survival",
                Map.of("signal", "start"));

        assertEquals("server:power.start", entry.event());
        assertEquals("Started the server", entry.description());
        assertEquals("survival", entry.serverId());
        assertEquals("u1", entry.actorId());
        assertEquals("operator", entry.actorUsername());
        assertEquals("10.0.0.5", entry.ip());
        assertFalse(entry.api());
        assertTrue(entry.timestampMillis() > 0);
        assertEquals(Map.of("signal", "start"), entry.properties());
    }

    @Test
    void entriesAreNewestFirstAndBoundedByTheLimit(@TempDir Path dir) throws IOException {
        ActivityLog log = log(dir);
        for (int i = 0; i < 5; i++) {
            log.record("server:file.write", "Edited file " + i, OWNER, "survival", Map.of());
        }

        List<ActivityLog.Entry> entries = log.forServer("survival", 3);

        assertEquals(3, entries.size());
        assertEquals("Edited file 4", entries.get(0).description());
        assertEquals("Edited file 2", entries.get(2).description());
    }

    @Test
    void entriesCanBeSelectedByServerAndByPerson(@TempDir Path dir) throws IOException {
        ActivityLog log = log(dir);
        ActivityLog.Actor bob = new ActivityLog.Actor("u2", "bob", "bob@example.com", "10.0.0.6", false);
        log.record("server:power.stop", "Stopped the server", OWNER, "survival", Map.of());
        log.record("server:file.write", "Edited a file", bob, "survival", Map.of());
        log.record("server:power.start", "Started the server", bob, "lobby", Map.of());

        assertEquals(2, log.forServer("survival", 10).size());
        assertEquals(1, log.forServer("lobby", 10).size());
        assertEquals(2, log.forActor("u2", 10).size());
        assertEquals("Started the server", log.forActor("u2", 1).get(0).description());
    }

    @Test
    void eventsCanBeFilteredTheWayTheInterfaceFiltersThem(@TempDir Path dir) throws IOException {
        ActivityLog log = log(dir);
        log.record("server:power.start", "Started the server", OWNER, "survival", Map.of());
        log.record("server:file.write", "Edited a file", OWNER, "survival", Map.of());

        assertEquals(1, log.recent("power", 10).size());
        assertEquals(2, log.recent("server:", 10).size());
        assertEquals(2, log.recent("", 10).size());
        assertEquals(0, log.recent("nothing-like-this", 10).size());
    }

    @Test
    void theLogSurvivesARestart(@TempDir Path dir) throws IOException {
        log(dir).record("server:power.start", "Started the server", OWNER, "survival", Map.of("signal", "start"));

        ActivityLog reloaded = log(dir);

        assertEquals(1, reloaded.size());
        assertEquals("Started the server", reloaded.forServer("survival", 10).get(0).description());
        assertEquals(Map.of("signal", "start"), reloaded.forServer("survival", 10).get(0).properties());
    }

    @Test
    void aDamagedLineCostsThatLineAndNothingElse(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("runtime").resolve("activity.jsonl");
        Files.createDirectories(file.getParent());
        ActivityLog log = log(dir);
        log.record("server:power.start", "Started the server", OWNER, "survival", Map.of());
        // Someone edited the file by hand; the line is nonsense, the rest must still load.
        Files.writeString(file, "{ this is not a record" + System.lineSeparator(),
                java.nio.charset.StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        log.record("server:power.stop", "Stopped the server", OWNER, "survival", Map.of());

        ActivityLog reloaded = log(dir);

        assertEquals(2, reloaded.size(), "both readable lines must survive");
        assertTrue(reloaded.recoveryReport().contains("unreadable"), reloaded.recoveryReport());
    }

    @Test
    void anActionIsRecordedEvenWhenTheLogCannotBeWritten(@TempDir Path dir) throws IOException {
        // A directory where the file should be: writing must fail without throwing at the caller.
        Path file = dir.resolve("runtime").resolve("activity.jsonl");
        Files.createDirectories(file);

        ActivityLog log = new ActivityLog(file);
        ActivityLog.Entry entry = log.record("server:power.start", "Started the server", OWNER, "survival", Map.of());

        assertNotEquals("", entry.id());
        assertTrue(log.recoveryReport().contains("could not be written"), log.recoveryReport());
    }

    @Test
    void everyEntryGetsItsOwnId(@TempDir Path dir) throws IOException {
        ActivityLog log = log(dir);
        ActivityLog.Entry first = log.record("a", "a", OWNER, "s", Map.of());
        ActivityLog.Entry second = log.record("b", "b", OWNER, "s", Map.of());

        assertNotEquals(first.id(), second.id());
    }

    @Test
    void aRecordWithoutAPersonIsStillUsable(@TempDir Path dir) throws IOException {
        ActivityLog log = log(dir);

        ActivityLog.Entry entry = log.record("node:boot", "The core started", null, "", Map.of());

        assertEquals("", entry.actorId());
        assertEquals("node:boot", entry.event());
        assertEquals(1, log.recent("", 10).size());
    }
}