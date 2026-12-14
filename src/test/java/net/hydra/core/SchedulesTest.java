package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Schedules: what an operator sets up so that a restart or a backup happens at 04:00 without them.
 *
 * <p>The parts that matter are the ones nobody watches: that a disabled schedule stays off, that a new one
 * runs once and not again before its next time, and that a failing step says so instead of disappearing.
 */
class SchedulesTest {

    private static Schedules.Schedule schedule(String serverId, String cron, boolean active,
                                               List<Schedules.Task> tasks) {
        long now = System.currentTimeMillis();
        return new Schedules.Schedule(Schedules.newId(), serverId, "nightly", cron, active, false, tasks,
                0L, 0L, now, now);
    }

    /** Records what a schedule told it to do. */
    private static final class Recorder implements Scheduler.Actions {
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<String> report = new CopyOnWriteArrayList<>();
        private String failOn = "";

        @Override
        public void command(String serverId, String command) throws Exception {
            record("command:" + serverId + ":" + command);
        }

        @Override
        public void power(String serverId, String action) throws Exception {
            record("power:" + serverId + ":" + action);
        }

        @Override
        public void backup(String serverId, String name) throws Exception {
            record("backup:" + serverId + ":" + name);
        }

        private void record(String call) throws IOException {
            calls.add(call);
            if (call.contains(failOn) && !failOn.isEmpty()) {
                throw new IOException("this step was made to fail");
            }
        }

        Recorder failingOn(String marker) {
            this.failOn = marker;
            return this;
        }
    }

    @Test
    void aScheduleIsWrittenReadAndComesBackWithItsNextRun(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Schedules.Schedule created = schedules.put(schedule("srv1", "0 4 * * *", true,
                List.of(new Schedules.Task("t1", "power", "restart", 1, false))));

        Schedules reloaded = new Schedules(dir.resolve("schedules.json"));
        Schedules.Schedule read = reloaded.byId(created.id()).orElseThrow();

        assertEquals("0 4 * * *", read.cron());
        assertEquals(1, read.tasks().size());
        assertEquals("restart", read.tasks().get(0).payload());
        assertTrue(read.nextRunMillis() > System.currentTimeMillis(), "and it knows when it runs next");
        assertEquals("", reloaded.recoveryReport());
    }

    @Test
    void aCronExpressionThatCannotRunIsRefusedWhenItIsWritten(@TempDir Path dir) {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> schedules.put(schedule("srv1", "0 99 * * *", true, List.of())));

        assertTrue(error.getMessage().contains("hour") || error.getMessage().contains("cron"), error.getMessage());
        assertTrue(schedules.all().isEmpty(), "and nothing was stored");
    }

    @Test
    void aScheduleThatIsDueRunsItsStepsInOrder(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Recorder recorder = new Recorder();
        Scheduler scheduler = new Scheduler(schedules, recorder, (serverId, message) -> { });
        long now = System.currentTimeMillis();
        schedules.put(new Schedules.Schedule(Schedules.newId(), "srv1", "nightly", "* * * * *", true, false,
                List.of(new Schedules.Task("t1", "command", "say hi", 1, false),
                        new Schedules.Task("t2", "backup", "nightly", 2, false)),
                0L, now - 60_000L, now, now));

        List<Schedules.Schedule> ran = scheduler.tick();

        assertEquals(1, ran.size());
        assertEquals(List.of("command:srv1:say hi", "backup:srv1:nightly"), recorder.calls,
                "steps run in the order they were written");
        assertFalse(scheduler.history().isEmpty());
        scheduler.close();
    }

    @Test
    void aScheduleWhoseTimePassedWhileTheCoreWasDownRunsWhenItComesBack(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        long now = System.currentTimeMillis();

        Schedules.Schedule overdue = schedules.put(new Schedules.Schedule(Schedules.newId(), "srv1", "nightly",
                "0 4 * * *", true, false, List.of(), 0L, now - 3_600_000L, now, now));

        assertEquals(1, schedules.due(now).size(), "yesterdays missed run must not be skipped");
        assertTrue(overdue.nextRunMillis() <= now);
    }

    @Test
    void anInactiveScheduleDoesNotRun(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Recorder recorder = new Recorder();
        Scheduler scheduler = new Scheduler(schedules, recorder, (serverId, message) -> { });
        Schedules.Schedule off = schedules.put(schedule("srv1", "* * * * *", false,
                List.of(new Schedules.Task("t1", "power", "restart", 1, false))));
        schedules.put(off.withTiming(0L, System.currentTimeMillis() - 1));

        assertTrue(scheduler.tick().isEmpty());
        assertTrue(recorder.calls.isEmpty(), "a disabled schedule must stay off");
        scheduler.close();
    }

    @Test
    void aFailingStepStopsTheRestUnlessTheOperatorSaidOtherwise(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Recorder recorder = new Recorder().failingOn("first");
        List<String> reports = new ArrayList<>();
        Scheduler scheduler = new Scheduler(schedules, recorder, (serverId, message) -> reports.add(message));
        // A daily expression, not "* * * * *": after a run the next time comes from the cron, and a schedule
        // that is due again a few milliseconds later makes this test depend on where the wall clock sits. A
        // `now - 1` next-run still makes it due immediately, whatever the expression says.
        Schedules.Schedule due = schedules.put(schedule("srv1", "0 4 * * *", true, List.of(
                new Schedules.Task("t1", "command", "first", 1, false),
                new Schedules.Task("t2", "command", "second", 2, false))));
        schedules.put(due.withTiming(0L, System.currentTimeMillis() - 1));

        scheduler.tick();

        assertEquals(List.of("command:srv1:first"), recorder.calls, "the second step is not attempted");
        assertTrue(reports.stream().anyMatch(message -> message.contains("could not")), reports.toString());

        Recorder forgiving = new Recorder().failingOn("first");
        Scheduler second = new Scheduler(schedules, forgiving, (serverId, message) -> { });
        Schedules.Schedule again = schedules.put(schedule("srv2", "0 4 * * *", true, List.of(
                new Schedules.Task("t1", "command", "first", 1, true),
                new Schedules.Task("t2", "command", "third", 2, false))));
        schedules.put(again.withTiming(0L, System.currentTimeMillis() - 1));

        second.tick();

        assertEquals(List.of("command:srv2:first", "command:srv2:third"), forgiving.calls,
                "continue_on_failure means the next step still happens");
        scheduler.close();
        second.close();
    }

    @Test
    void anActionThisCoreCannotDoIsReportedRatherThanIgnored(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Recorder recorder = new Recorder();
        List<String> reports = new CopyOnWriteArrayList<>();
        Scheduler scheduler = new Scheduler(schedules, recorder, (serverId, message) -> reports.add(message));
        Schedules.Schedule due = schedules.put(schedule("srv1", "* * * * *", true,
                List.of(new Schedules.Task("t1", "teleport", "somewhere", 1, false))));
        schedules.put(due.withTiming(0L, System.currentTimeMillis() - 1));

        scheduler.tick();

        assertTrue(recorder.calls.isEmpty());
        assertTrue(reports.stream().anyMatch(message -> message.contains("teleport")), reports.toString());
        scheduler.close();
    }

    /**
     * A schedule that has run does not run again until its own cron says so.
     *
     * <p>This used to be expressed as three ticks inside one minute with an every-minute expression, which
     * also made it depend on the wall clock: if the minute rolled over between two of the ticks, the schedule
     * was legitimately due again and the test failed for being right. The daily expression here tests the same
     * property - it ran once and was rescheduled to its next time - without the race.
     */
    @Test
    void aScheduleThatRanOnceDoesNotRunAgainUntilItsNextTime(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Recorder recorder = new Recorder();
        Scheduler scheduler = new Scheduler(schedules, recorder, (serverId, message) -> { });
        Schedules.Schedule due = schedules.put(schedule("srv1", "0 4 * * *", true,
                List.of(new Schedules.Task("t1", "power", "restart", 1, false))));
        schedules.put(due.withTiming(0L, System.currentTimeMillis() - 1));

        scheduler.tick();
        scheduler.tick();
        scheduler.tick();

        assertEquals(1, recorder.calls.size(), "it must not run again before its next time: " + recorder.calls);
        scheduler.close();
    }

    @Test
    void schedulesBelongToOneServerAndGoAwayWithIt(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        schedules.put(schedule("srv1", "0 4 * * *", true, List.of()));
        schedules.put(schedule("srv2", "0 5 * * *", true, List.of()));

        assertEquals(1, schedules.forServer("srv1").size());
        assertEquals(2, schedules.all().size());

        schedules.removeForServer("srv1");

        assertEquals(0, schedules.forServer("srv1").size());
        assertEquals(1, schedules.all().size(), "the other server keeps its schedule");
    }

    @Test
    void anUnreadableScheduleIsDroppedWithoutTakingTheOthersWithIt(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("schedules.json");
        java.nio.file.Files.writeString(file, """
                {"version":1,"schedules":[
                  {"id":"a","server":"srv1","name":"good","cron":"0 4 * * *","active":true,"tasks":[]},
                  {"id":"b","server":"srv1","name":"bad","cron":"not a cron at all","active":true,"tasks":[]}
                ]}""");

        Schedules schedules = new Schedules(file);

        assertEquals(1, schedules.all().size());
        assertEquals("good", schedules.all().get(0).name());
        assertTrue(schedules.recoveryReport().contains("bad") || schedules.recoveryReport().contains("dropped"),
                schedules.recoveryReport());
    }

    @Test
    void onlyWhenOnlineIsHonouredBySkippingNotByRunningAnyway(@TempDir Path dir) throws Exception {
        Schedules schedules = new Schedules(dir.resolve("schedules.json"));
        Recorder recorder = new Recorder();
        Scheduler scheduler = new Scheduler(schedules, recorder, (serverId, message) -> { })
                .withRunningCheck(serverId -> false);
        Schedules.Schedule due = schedules.put(new Schedules.Schedule(Schedules.newId(), "srv1", "nightly",
                "* * * * *", true, true, List.of(new Schedules.Task("t1", "command", "save-all", 1, false)),
                0L, System.currentTimeMillis() - 1, System.currentTimeMillis(), System.currentTimeMillis()));
        schedules.put(due.withTiming(0L, System.currentTimeMillis() - 1));

        scheduler.tick();

        assertTrue(recorder.calls.isEmpty(), "the server is not running, so nothing was sent to it");
        assertTrue(scheduler.history().stream().anyMatch(entry -> entry.contains("skipped")),
                scheduler.history().toString());
        scheduler.close();
    }
}