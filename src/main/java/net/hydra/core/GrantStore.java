package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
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
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Which person may do what on which server.
 *
 * <p>Stored apart from the instance state on purpose: deleting a server must not be able to leave
 * a grant behind that a future server with the same id would inherit, so {@link #revokeForInstance}
 * exists and is called when a server is destroyed. The same for accounts.
 *
 * <p>One instance per file: the store caches what it loaded, so a second store over the same path
 * would answer from a stale copy. The core owns exactly one.
 */
public final class GrantStore {

    public record Grant(String userId, String instanceId, Set<Permission> permissions) {
        public Grant {
            permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        }

        public boolean isEmpty() {
            return permissions.isEmpty();
        }
    }

    private static final int SCHEMA_VERSION = 1;
    private static final char KEY_SEPARATOR = '\u0000';

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, Grant> grants = new LinkedHashMap<>();
    private String recoveryReport = "";

    public GrantStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        load();
    }

    public Set<Permission> permissionsFor(String userId, String instanceId) {
        lock.lock();
        try {
            Grant grant = grants.get(key(userId, instanceId));
            return grant == null ? Set.of() : grant.permissions();
        } finally {
            lock.unlock();
        }
    }

    public List<Grant> forUser(String userId) {
        lock.lock();
        try {
            return grants.values().stream().filter(g -> g.userId().equals(userId)).toList();
        } finally {
            lock.unlock();
        }
    }

    public List<Grant> forInstance(String instanceId) {
        lock.lock();
        try {
            return grants.values().stream().filter(g -> g.instanceId().equals(instanceId)).toList();
        } finally {
            lock.unlock();
        }
    }

    public String recoveryReport() {
        lock.lock();
        try {
            return recoveryReport;
        } finally {
            lock.unlock();
        }
    }

    /** Replaces the person's permissions on one server. An empty set is a revoke. */
    public void grant(String userId, String instanceId, Set<Permission> permissions) throws IOException {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(instanceId, "instanceId");
        if (permissions == null || permissions.isEmpty()) {
            revoke(userId, instanceId);
            return;
        }
        lock.lock();
        try {
            String key = key(userId, instanceId);
            Grant previous = grants.put(key, new Grant(userId, instanceId, permissions));
            persistRollingBack(key, previous);
        } finally {
            lock.unlock();
        }
    }

    public void revoke(String userId, String instanceId) throws IOException {
        lock.lock();
        try {
            String key = key(userId, instanceId);
            Grant previous = grants.remove(key);
            if (previous == null) {
                return;
            }
            persistRollingBack(key, previous);
        } finally {
            lock.unlock();
        }
    }

    /** Drops every grant for a server. Call this when the server is destroyed. */
    public void revokeForInstance(String instanceId) throws IOException {
        removeWhere(grant -> grant.instanceId().equals(instanceId));
    }

    /** Drops every grant for an account. Call this when the account is deleted. */
    public void revokeForUser(String userId) throws IOException {
        removeWhere(grant -> grant.userId().equals(userId));
    }

    private void removeWhere(java.util.function.Predicate<Grant> predicate) throws IOException {
        lock.lock();
        try {
            List<Grant> removed = grants.values().stream().filter(predicate).toList();
            if (removed.isEmpty()) {
                return;
            }
            for (Grant grant : removed) {
                grants.remove(key(grant.userId(), grant.instanceId()));
            }
            try {
                persist();
            } catch (IOException e) {
                for (Grant grant : removed) {
                    grants.put(key(grant.userId(), grant.instanceId()), grant);
                }
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    private void persistRollingBack(String key, Grant previous) throws IOException {
        try {
            persist();
        } catch (IOException e) {
            if (previous == null) {
                grants.remove(key);
            } else {
                grants.put(key, previous);
            }
            throw e;
        }
    }

    private void persist() throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonArray array = new JsonArray();
        for (Grant grant : grants.values()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("user", grant.userId());
            entry.addProperty("instance", grant.instanceId());
            JsonArray permissions = new JsonArray();
            grant.permissions().stream().map(Permission::wire).sorted().forEach(permissions::add);
            entry.add("permissions", permissions);
            array.add(entry);
        }
        root.add("grants", array);
        AtomicFile.write(file, GSON.toJson(root));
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
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            JsonArray array = root.getAsJsonArray("grants");
            if (array == null) {
                return;
            }
            for (var entry : array) {
                try {
                    JsonObject object = entry.getAsJsonObject();
                    String userId = object.get("user").getAsString();
                    String instanceId = object.get("instance").getAsString();
                    List<String> names = new ArrayList<>();
                    object.getAsJsonArray("permissions").forEach(p -> names.add(p.getAsString()));
                    Set<Permission> permissions = Permission.parseAll(names);
                    if (permissions.size() != names.size()) {
                        dropped.add("ignored unknown permissions on <" + userId + "> at <" + instanceId + ">");
                    }
                    if (userId.isBlank() || instanceId.isBlank() || permissions.isEmpty()) {
                        dropped.add("dropped an empty grant entry");
                        continue;
                    }
                    String key = key(userId, instanceId);
                    if (grants.containsKey(key)) {
                        dropped.add("ignored a duplicate grant for <" + userId + "> at <" + instanceId + ">");
                        continue;
                    }
                    grants.put(key, new Grant(userId, instanceId, permissions));
                } catch (RuntimeException e) {
                    dropped.add("dropped an unreadable grant entry (" + e.getClass().getSimpleName() + ")");
                }
            }
        } catch (RuntimeException e) {
            quarantine(e, dropped);
        }
        if (!dropped.isEmpty()) {
            recoveryReport = file.getFileName() + ": " + String.join("; ", dropped);
        }
    }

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

    private static String key(String userId, String instanceId) {
        return userId + KEY_SEPARATOR + instanceId;
    }
}