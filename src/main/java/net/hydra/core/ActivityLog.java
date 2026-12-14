package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Who did what, and when.
 *
 * <p>The panel shows this to subusers and to the owner, so it is also the answer to "who stopped my
 * server" - which makes it a security feature, not a nicety. It is append-only: one line of JSON per
 * event, oldest lines dropped once the log is large enough. A damaged line costs that line and
 * nothing else, which is the same rule the state files follow.
 *
 * <p>Reads come from a bounded in-memory window, so a large log never means reading a large file to
 * answer a page of it.
 */
public final class ActivityLog {

    /** One recorded action. */
    public record Entry(String id, long timestampMillis, String batch, String event, String description,
                        String ip, boolean api, String actorId, String actorUsername, String actorEmail,
                        String serverId, Map<String, String> properties) {

        public Entry {
            properties = properties == null ? Map.of() : Map.copyOf(properties);
        }
    }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MEMORY_WINDOW = 2_000;
    private static final int ROTATE_AT_LINES = 20_000;
    private static final int KEEP_AFTER_ROTATION = 10_000;

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Entry> window = new ArrayDeque<>();
    private long sequence = 0L;
    private String recoveryReport = "";

    public ActivityLog(Path file) {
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

    /** Records an action. A log that cannot be written must not fail the action itself. */
    public Entry record(String event, String description, Actor actor, String serverId,
                        Map<String, String> properties) {
        long now = System.currentTimeMillis();
        lock.lock();
        try {
            sequence++;
            Entry entry = new Entry(newId(now, sequence), now, String.valueOf(now / 1000L), event, description,
                    actor == null ? "" : actor.ip(), actor != null && actor.api(),
                    actor == null ? "" : actor.id(), actor == null ? "" : actor.username(),
                    actor == null ? "" : actor.email(), serverId == null ? "" : serverId, properties);
            window.addLast(entry);
            while (window.size() > MEMORY_WINDOW) {
                window.removeFirst();
            }
            append(entry);
            return entry;
        } finally {
            lock.unlock();
        }
    }

    /** The person a record is attributed to. */
    public record Actor(String id, String username, String email, String ip, boolean api) {
    }

    /** Entries for one server, newest first. */
    public List<Entry> forServer(String serverId, int limit) {
        return select(entry -> entry.serverId().equals(serverId), limit);
    }

    /** Entries by one person, newest first. */
    public List<Entry> forActor(String actorId, int limit) {
        return select(entry -> entry.actorId().equals(actorId), limit);
    }

    /** Entries matching an event filter; a blank filter matches everything. */
    public List<Entry> recent(String eventFilter, int limit) {
        String filter = eventFilter == null ? "" : eventFilter.trim();
        if (filter.isEmpty()) {
            return select(entry -> true, limit);
        }
        return select(entry -> entry.event().contains(filter), limit);
    }

    private List<Entry> select(java.util.function.Predicate<Entry> predicate, int limit) {
        int wanted = Math.max(1, Math.min(limit, MEMORY_WINDOW));
        lock.lock();
        try {
            List<Entry> matches = new ArrayList<>();
            var iterator = window.descendingIterator();
            while (iterator.hasNext() && matches.size() < wanted) {
                Entry entry = iterator.next();
                if (predicate.test(entry)) {
                    matches.add(entry);
                }
            }
            return matches;
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return window.size();
        } finally {
            lock.unlock();
        }
    }

    private void append(Entry entry) {
        try {
            Files.createDirectories(file.getParent());
            JsonObject object = toJson(entry);
            Files.writeString(file, GSON.toJson(object) + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            rotateIfLarge();
        } catch (IOException e) {
            // The action happened; the record of it did not. Losing the audit line must not undo it.
            recoveryReport = "the activity log could not be written: " + e.getMessage();
        }
    }

    private void rotateIfLarge() throws IOException {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return;
        }
        if (lines.size() <= ROTATE_AT_LINES) {
            return;
        }
        List<String> kept = new ArrayList<>(lines.subList(lines.size() - KEEP_AFTER_ROTATION, lines.size()));
        AtomicFile.write(file, String.join(System.lineSeparator(), kept) + System.lineSeparator());
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            recoveryReport = "the activity log could not be read: " + e.getMessage();
            return;
        }
        int dropped = 0;
        int from = Math.max(0, lines.size() - MEMORY_WINDOW);
        for (String line : lines.subList(from, lines.size())) {
            if (line.isBlank()) {
                continue;
            }
            try {
                Entry entry = fromJson(JsonParser.parseString(line).getAsJsonObject());
                window.addLast(entry);
            } catch (RuntimeException e) {
                dropped++;
            }
        }
        if (dropped > 0) {
            recoveryReport = file.getFileName() + ": ignored " + dropped + " unreadable line(s)";
        }
    }

    private static JsonObject toJson(Entry entry) {
        JsonObject object = new JsonObject();
        object.addProperty("id", entry.id());
        object.addProperty("timestamp", entry.timestampMillis());
        object.addProperty("batch", entry.batch());
        object.addProperty("event", entry.event());
        object.addProperty("description", entry.description());
        object.addProperty("ip", entry.ip());
        object.addProperty("api", entry.api());
        object.addProperty("actor_id", entry.actorId());
        object.addProperty("actor_username", entry.actorUsername());
        object.addProperty("actor_email", entry.actorEmail());
        object.addProperty("server", entry.serverId());
        JsonObject properties = new JsonObject();
        new java.util.TreeMap<>(entry.properties()).forEach(properties::addProperty);
        object.add("properties", properties);
        return object;
    }

    private static Entry fromJson(JsonObject object) {
        Map<String, String> properties = new LinkedHashMap<>();
        if (object.has("properties") && object.get("properties").isJsonObject()) {
            object.getAsJsonObject("properties").entrySet()
                    .forEach(entry -> properties.put(entry.getKey(), entry.getValue().getAsString()));
        }
        return new Entry(
                object.get("id").getAsString(),
                object.has("timestamp") ? object.get("timestamp").getAsLong() : 0L,
                object.has("batch") ? object.get("batch").getAsString() : "",
                object.get("event").getAsString(),
                object.has("description") ? object.get("description").getAsString() : "",
                object.has("ip") ? object.get("ip").getAsString() : "",
                object.has("api") && object.get("api").getAsBoolean(),
                object.has("actor_id") ? object.get("actor_id").getAsString() : "",
                object.has("actor_username") ? object.get("actor_username").getAsString() : "",
                object.has("actor_email") ? object.get("actor_email").getAsString() : "",
                object.has("server") ? object.get("server").getAsString() : "",
                properties);
    }

    private static String newId(long millis, long sequence) {
        return Long.toString(millis, 36) + "-" + Long.toString(sequence, 36);
    }

    /** The durable file, for operators who want to keep it elsewhere. */
    public Path file() {
        return file;
    }
}
