package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The schedules an operator has set, for every server.
 *
 * <p>One JSON file, written atomically, because a schedule that survives a restart is the whole point of a
 * schedule. Each one knows when it last ran and when it runs next, so the interface can show both without
 * recomputing anything from the cron expression.
 */
public final class Schedules {

    /** One step of a schedule. */
    public record Task(String id, String action, String payload, int sequenceId, boolean continueOnFailure) {

        public Task {
            action = action == null ? "" : action.trim();
            payload = payload == null ? "" : payload;
        }

        /** The actions the interface offers, and the only ones we run. */
        public static final List<String> ACTIONS = List.of("command", "power", "backup");
    }

    /** One schedule. */
    public record Schedule(String id, String serverId, String name, String cron, boolean active,
                           boolean onlyWhenOnline, List<Task> tasks, long lastRunMillis, long nextRunMillis,
                           long createdAtMillis, long updatedAtMillis) {

        public Schedule {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
        }

        public Cron parsedCron() {
            return Cron.of(cron);
        }

        public Schedule withTiming(long lastRun, long nextRun) {
            return new Schedule(id, serverId, name, cron, active, onlyWhenOnline, tasks, lastRun, nextRun,
                    createdAtMillis, updatedAtMillis);
        }

        public Schedule withEnabled(boolean enabled) {
            return new Schedule(id, serverId, name, cron, enabled, onlyWhenOnline, tasks, lastRunMillis,
                    nextRunMillis, createdAtMillis, System.currentTimeMillis());
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Schedule> schedules = new LinkedHashMap<>();
    private String recoveryReport = "";

    public Schedules(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        load();
    }

    public String recoveryReport() {
        lock.lock();
        try {
            return recoveryReport;
        } finally {
            lock.unlock();
        }
    }

    /** Everything set for one server, newest first. */
    public List<Schedule> forServer(String serverId) {
        lock.lock();
        try {
            List<Schedule> mine = new ArrayList<>();
            for (Schedule schedule : schedules.values()) {
                if (schedule.serverId().equals(serverId)) {
                    mine.add(schedule);
                }
            }
            return mine;
        } finally {
            lock.unlock();
        }
    }

    public Optional<Schedule> byId(String id) {
        lock.lock();
        try {
            return Optional.ofNullable(schedules.get(id));
        } finally {
            lock.unlock();
        }
    }

    /** Creates or replaces a schedule, filling in when it runs next. */
    public Schedule put(Schedule schedule) throws IOException {
        Schedule prepared = schedule;
        long now = System.currentTimeMillis();
        boolean overdue = schedule.nextRunMillis() > 0 && schedule.nextRunMillis() <= now;
        try {
            ZonedDateTime next = Cron.of(schedule.cron()).nextFromNow();
            // A schedule whose time has already come stays overdue, so a core that was down at 04:00 does the
            // work when it comes back instead of silently skipping a night. Anything else gets a fresh next run.
            prepared = schedule.withTiming(schedule.lastRunMillis(), overdue
                    ? schedule.nextRunMillis()
                    : (next == null ? 0L : next.toInstant().toEpochMilli()));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("that cron expression cannot be run: " + e.getMessage(), e);
        }
        lock.lock();
        try {
            schedules.put(prepared.id(), prepared);
            persistLocked();
            return prepared;
        } finally {
            lock.unlock();
        }
    }

    /** Records that a schedule ran, and when it will run again. */
    public Schedule ran(String id, long whenMillis) throws IOException {
        lock.lock();
        try {
            Schedule existing = schedules.get(id);
            if (existing == null) {
                throw new IllegalArgumentException("no schedule with id <" + id + ">");
            }
            ZonedDateTime next = Cron.of(existing.cron()).next(ZonedDateTime.ofInstant(
                    java.time.Instant.ofEpochMilli(whenMillis), ZoneOffset.UTC));
            Schedule updated = existing.withTiming(whenMillis, next == null ? 0L : next.toInstant().toEpochMilli());
            schedules.put(id, updated);
            persistLocked();
            return updated;
        } finally {
            lock.unlock();
        }
    }

    public void remove(String id) throws IOException {
        lock.lock();
        try {
            if (schedules.remove(id) == null) {
                return;
            }
            persistLocked();
        } finally {
            lock.unlock();
        }
    }

    /** Removes every schedule of a server, for when the server itself goes away. */
    public void removeForServer(String serverId) throws IOException {
        lock.lock();
        try {
            boolean changed = schedules.values().removeIf(schedule -> schedule.serverId().equals(serverId));
            if (changed) {
                persistLocked();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * The schedules that are due at {@code now}: active, and whose next run has arrived.
     *
     * <p>A schedule whose next run was never computed (because it was written by hand) is due as soon as its
     * expression matches this minute, so an edited file behaves like a created schedule.
     */
    public List<Schedule> due(long nowMillis) {
        lock.lock();
        try {
            List<Schedule> due = new ArrayList<>();
            for (Schedule schedule : schedules.values()) {
                if (!schedule.active()) {
                    continue;
                }
                boolean ready = schedule.nextRunMillis() > 0
                        ? schedule.nextRunMillis() <= nowMillis
                        : Cron.of(schedule.cron()).matches(ZonedDateTime.now(ZoneOffset.UTC));
                if (ready) {
                    due.add(schedule);
                }
            }
            return due;
        } finally {
            lock.unlock();
        }
    }

    public List<Schedule> all() {
        lock.lock();
        try {
            return List.copyOf(schedules.values());
        } finally {
            lock.unlock();
        }
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            recoveryReport = "could not read the schedules: " + e.getMessage();
            return;
        }
        List<String> dropped = new ArrayList<>();
        try {
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            JsonArray array = root.has("schedules") ? root.getAsJsonArray("schedules") : new JsonArray();
            for (JsonElement element : array) {
                try {
                    JsonObject object = element.getAsJsonObject();
                    Schedule schedule = new Schedule(
                            object.get("id").getAsString(),
                            object.get("server").getAsString(),
                            object.get("name").getAsString(),
                            object.get("cron").getAsString(),
                            object.has("active") && object.get("active").getAsBoolean(),
                            object.has("onlyWhenOnline") && object.get("onlyWhenOnline").getAsBoolean(),
                            tasksOf(object),
                            object.has("lastRun") ? object.get("lastRun").getAsLong() : 0L,
                            object.has("nextRun") ? object.get("nextRun").getAsLong() : 0L,
                            object.has("createdAt") ? object.get("createdAt").getAsLong() : 0L,
                            object.has("updatedAt") ? object.get("updatedAt").getAsLong() : 0L);
                    Cron.of(schedule.cron());
                    schedules.put(schedule.id(), schedule);
                } catch (RuntimeException e) {
                    dropped.add("dropped a schedule that could not be read (" + e.getMessage() + ")");
                }
            }
        } catch (RuntimeException e) {
            dropped.add("the schedules file is unreadable: " + e.getMessage());
        }
        if (!dropped.isEmpty()) {
            recoveryReport = String.join("; ", dropped);
        }
    }

    private static List<Task> tasksOf(JsonObject schedule) {
        List<Task> tasks = new ArrayList<>();
        JsonElement element = schedule.get("tasks");
        if (element != null && element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                JsonObject task = item.getAsJsonObject();
                tasks.add(new Task(
                        task.has("id") ? task.get("id").getAsString() : newId(),
                        task.has("action") ? task.get("action").getAsString() : "",
                        task.has("payload") ? task.get("payload").getAsString() : "",
                        task.has("sequence") ? task.get("sequence").getAsInt() : tasks.size() + 1,
                        task.has("continueOnFailure") && task.get("continueOnFailure").getAsBoolean()));
            }
        }
        return tasks;
    }

    private void persistLocked() throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        JsonArray array = new JsonArray();
        for (Schedule schedule : schedules.values()) {
            JsonObject object = new JsonObject();
            object.addProperty("id", schedule.id());
            object.addProperty("server", schedule.serverId());
            object.addProperty("name", schedule.name());
            object.addProperty("cron", schedule.cron());
            object.addProperty("active", schedule.active());
            object.addProperty("onlyWhenOnline", schedule.onlyWhenOnline());
            object.addProperty("lastRun", schedule.lastRunMillis());
            object.addProperty("nextRun", schedule.nextRunMillis());
            object.addProperty("createdAt", schedule.createdAtMillis());
            object.addProperty("updatedAt", schedule.updatedAtMillis());
            JsonArray tasks = new JsonArray();
            for (Task task : schedule.tasks()) {
                JsonObject item = new JsonObject();
                item.addProperty("id", task.id());
                item.addProperty("action", task.action());
                item.addProperty("payload", task.payload());
                item.addProperty("sequence", task.sequenceId());
                item.addProperty("continueOnFailure", task.continueOnFailure());
                tasks.add(item);
            }
            object.add("tasks", tasks);
            array.add(object);
        }
        root.add("schedules", array);
        AtomicFile.write(file, GSON.toJson(root));
    }

    /** An id for a schedule or a task; short, lowercase and unpredictable enough to be a key. */
    public static String newId() {
        byte[] random = new byte[8];
        new java.security.SecureRandom().nextBytes(random);
        return java.util.HexFormat.of().formatHex(random);
    }
}