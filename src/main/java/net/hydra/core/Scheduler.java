package net.hydra.core;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Runs the schedules that have come round.
 *
 * <p>One thread, waking on a fixed tick, asking the store what is due. What a schedule *does* is injected
 * ({@link Actions}), because starting a server, sending a command and taking a backup are three different
 * parts of the core and a schedule should not know about any of them.
 *
 * <p>Every failure is reported to the server's console and to the activity log: a schedule that silently
 * does nothing is worse than one that fails loudly at 04:00.
 */
public final class Scheduler implements AutoCloseable {

    /** What a schedule's task can do. */
    public interface Actions {
        void command(String serverId, String command) throws Exception;

        void power(String serverId, String action) throws Exception;

        void backup(String serverId, String name) throws Exception;
    }

    /** How a failure is reported, so the caller decides where it lands. */
    public interface Reporter {
        void report(String serverId, String message);
    }

    /** How often the store is asked. Fine enough that a schedule runs within half a minute of its time. */
    private static final Duration TICK = Duration.ofSeconds(20);

    private final Schedules schedules;
    private final Actions actions;
    private final Reporter reporter;
    private final List<String> history = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService executor;
    private volatile boolean closed;

    public Scheduler(Schedules schedules, Actions actions, Reporter reporter) {
        this.schedules = schedules;
        this.actions = actions;
        this.reporter = reporter == null ? (serverId, message) -> { } : reporter;
    }

    public Scheduler start() {
        if (executor != null) {
            return this;
        }
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "hydra-schedules");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::tickQuietly, TICK.toSeconds(), TICK.toSeconds(), TimeUnit.SECONDS);
        return this;
    }

    /**
     * Runs everything that is due right now.
     *
     * @return the schedules that ran, for a caller that wants to say so
     */
    public List<Schedules.Schedule> tick() {
        long now = System.currentTimeMillis();
        List<Schedules.Schedule> ran = new CopyOnWriteArrayList<>();
        for (Schedules.Schedule schedule : schedules.due(now)) {
            if (schedule.onlyWhenOnline() && !isRunning(schedule.serverId())) {
                // The operator asked for "only when the server is running": skipping is the correct behaviour,
                // and it is recorded so nobody wonders why nothing happened.
                history.add(schedule.name() + ": skipped, the server is not running");
                try {
                    schedules.ran(schedule.id(), now);
                } catch (java.io.IOException e) {
                    report(schedule.serverId(), "a schedule could not be rescheduled: " + e.getMessage());
                }
                continue;
            }
            run(schedule, now);
            ran.add(schedule);
        }
        return ran;
    }

    private void report(String serverId, String message) {
        reporter.report(serverId, message);
    }

    /** The last few things the scheduler did, for a screen that wants to show them. */
    public List<String> history() {
        return List.copyOf(history);
    }

    private void run(Schedules.Schedule schedule, long now) {
        for (Schedules.Task task : schedule.tasks()) {
            boolean ok = perform(schedule, task);
            if (!ok && !task.continueOnFailure()) {
                history.add(schedule.name() + ": stopped after the failing " + task.action() + " task");
                break;
            }
        }
        try {
            schedules.ran(schedule.id(), now);
        } catch (java.io.IOException e) {
            report(schedule.serverId(), "a schedule ran but could not be rescheduled: " + e.getMessage());
        }
    }

    private boolean perform(Schedules.Schedule schedule, Schedules.Task task) {
        try {
            switch (task.action()) {
                case "command" -> actions.command(schedule.serverId(), task.payload());
                case "power" -> actions.power(schedule.serverId(), task.payload());
                case "backup" -> actions.backup(schedule.serverId(), task.payload());
                default -> {
                    report(schedule.serverId(), "\"" + schedule.name() + "\" asks for an action this core"
                            + " cannot do: <" + task.action() + ">");
                    history.add(schedule.name() + ": unknown action " + task.action());
                    return false;
                }
            }
            history.add(schedule.name() + ": " + task.action() + " done");
            return true;
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            report(schedule.serverId(), "\"" + schedule.name() + "\" could not " + task.action() + ": " + reason);
            history.add(schedule.name() + ": " + task.action() + " failed (" + reason + ")");
            return false;
        }
    }

    /** Set by the caller that knows how to look a server up; running state matters only for one option. */
    private java.util.function.Predicate<String> runningCheck = serverId -> true;

    public Scheduler withRunningCheck(java.util.function.Predicate<String> check) {
        this.runningCheck = check == null ? serverId -> true : check;
        return this;
    }

    private boolean isRunning(String serverId) {
        return runningCheck.test(serverId);
    }

    private void tickQuietly() {
        if (closed) {
            return;
        }
        try {
            tick();
        } catch (RuntimeException e) {
            // The scheduler thread must survive anything a single tick does.
            reporter.report("", "the scheduler tick failed: " + e.getMessage());
        }
    }

    public static String nowInUtc() {
        return ZonedDateTime.now(ZoneOffset.UTC).toString();
    }

    @Override
    public void close() {
        closed = true;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }
}