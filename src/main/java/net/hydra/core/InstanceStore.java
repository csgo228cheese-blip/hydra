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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The durable record of which instances the operator asked for.
 *
 * <p>This file is the only thing that survives a restart, so it is written the way a
 * database writes a page: serialise, flush to a temporary sibling, fsync, then rename
 * over the target. A crash at any point leaves either the old file or the new one,
 * never a half-written mix. Reads never throw at the caller: a file that cannot be
 * parsed is moved aside and reported through {@link #recoveryReport()} so the core can
 * start and tell the operator what it lost, instead of refusing to boot or - worse - 
 * silently rewriting the file.
 *
 * <p>Per-entry recovery matters as much as whole-file recovery: one hand-edited entry
 * with an unsafe id must not cost the operator every other server.
 */
public final class InstanceStore {

    /**
     * An id becomes a directory name, so it is restricted to what cannot escape a parent.
     * The length allows a Pterodactyl server uuid (36 characters), because that is what the
     * panel sends when it creates a server.
     */
    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9_-]{0,35}");

    private static final int SCHEMA_VERSION = 1;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, Instance> instances = new LinkedHashMap<>();
    private String recoveryReport = "";

    public InstanceStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        load();
    }

    /**
     * True when {@code id} is safe to use as a directory name. Rejects traversal,
     * separators, control characters, uppercase and anything longer than 32 characters.
     */
    public static boolean isValidId(String id) {
        return id != null && ID_PATTERN.matcher(id).matches();
    }

    public List<Instance> all() {
        lock.lock();
        try {
            return List.copyOf(instances.values());
        } finally {
            lock.unlock();
        }
    }

    public Optional<Instance> get(String id) {
        lock.lock();
        try {
            return Optional.ofNullable(instances.get(id));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Adds or replaces an instance and makes the change durable before returning.
     *
     * @throws IllegalArgumentException when {@code instance.id()} is not a safe id
     * @throws IOException              when the state file could not be written; the
     *                                  in-memory state is rolled back so that memory and
     *                                  disk never disagree about what exists
     */
    public void put(Instance instance) throws IOException {
        Objects.requireNonNull(instance, "instance");
        if (!isValidId(instance.id())) {
            throw new IllegalArgumentException("unsafe instance id: <" + instance.id() + ">");
        }
        lock.lock();
        try {
            Instance previous = instances.put(instance.id(), instance);
            try {
                persistLocked();
            } catch (IOException e) {
                if (previous == null) {
                    instances.remove(instance.id());
                } else {
                    instances.put(instance.id(), previous);
                }
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes an instance and makes the removal durable. Removing an unknown id is a
     * no-op, so a repeated delete is not an error the caller has to special-case.
     */
    public void remove(String id) throws IOException {
        lock.lock();
        try {
            if (instances.remove(id) == null) {
                return;
            }
            try {
                persistLocked();
            } catch (IOException e) {
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Human-readable account of anything dropped while loading. Empty when the file was
     * read in full. The core prints this at startup and surfaces it through the API.
     */
    public String recoveryReport() {
        lock.lock();
        try {
            return recoveryReport;
        } finally {
            lock.unlock();
        }
    }

    public Path file() {
        return file;
    }

    /** Alias kept for callers that read better with the accessor prefix. */
    public String getRecoveryReport() {
        return recoveryReport();
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            recoveryReport = "could not read " + file.getFileName() + ": " + e.getMessage();
            return;
        }

        List<String> dropped = new ArrayList<>();
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                throw new IllegalStateException("top level is not a JSON object");
            }
            JsonElement entries = parsed.getAsJsonObject().get("instances");
            if (entries == null || entries.isJsonNull()) {
                return;
            }
            if (!entries.isJsonArray()) {
                throw new IllegalStateException("\"instances\" is not an array");
            }
            JsonArray array = entries.getAsJsonArray();
            for (JsonElement entry : array) {
                readEntry(entry, dropped);
            }
        } catch (RuntimeException e) {
            quarantine(e, dropped);
        }

        if (!dropped.isEmpty()) {
            recoveryReport = file.getFileName() + ": " + String.join("; ", dropped);
        }
    }

    private void readEntry(JsonElement entry, List<String> dropped) {
        try {
            Instance instance = GSON.fromJson(entry, Instance.class);
            if (instance == null) {
                dropped.add("ignored an empty entry");
                return;
            }
            if (!isValidId(instance.id())) {
                dropped.add("dropped instance entry (unsafe id <" + instance.id() + ">)");
                return;
            }
            if (instances.containsKey(instance.id())) {
                dropped.add("ignored a duplicate entry for <" + instance.id() + ">");
                return;
            }
            instances.put(instance.id(), instance);
        } catch (RuntimeException e) {
            dropped.add("dropped an unreadable instance entry (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
        }
    }

    /**
     * Moves an unreadable file aside instead of overwriting it: the bytes may be the only
     * record of the operator's servers.
     */
    private void quarantine(RuntimeException cause, List<String> dropped) {
        Path target = file.resolveSibling(file.getFileName() + ".corrupt");
        String reason = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        try {
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
            dropped.add(file.getFileName() + " is unreadable (moved to " + target.getFileName() + "): " + reason);
        } catch (IOException e) {
            dropped.add(file.getFileName() + " is unreadable and could not be moved aside: " + e.getMessage());
        }
    }

    private void persistLocked() throws IOException {
        AtomicFile.write(file, serialise());
    }

    private String serialise() {
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonArray array = new JsonArray();
        for (Instance instance : instances.values()) {
            array.add(GSON.toJsonTree(instance, Instance.class));
        }
        root.add("instances", array);
        return GSON.toJson(root);
    }
}
