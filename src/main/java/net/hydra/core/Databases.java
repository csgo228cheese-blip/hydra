package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The databases this core has allocated, and the one place that decides their names.
 *
 * <p>The file is the record and the running code is the truth, exactly like the instance store: the
 * panel asks here for what a server owns, and MySQL is told to match by {@link MySqlAdmin}. A restart
 * therefore does not lose which database belongs to which server, and two servers cannot be handed the
 * same name because every name is built from the server's own identifier.
 *
 * <p>The password is stored sealed. A database password has to be shown to the operator and re-read to
 * answer the panel, so it cannot be hashed; leaving it in plaintext would mean that a copy of
 * {@code databases.json} - a backup, a downloaded volume - hands over every database. The sealed value
 * is unsealed on the way out and sealed on the way in through the panel's {@link SecretBox}.
 *
 * <p>Nothing here talks SQL. Whether a database can actually be created is {@link MySqlAdmin}'s problem;
 * this class only remembers what was created, which is what lets the two be tested apart.
 */
public final class Databases {

    /**
     * The most a database name may be, because Pterodactyl validates against this and because MySQL's
     * own limit leaves room for the {@code s123_} prefix plus a usable name.
     */
    public static final int MAX_NAME_LENGTH = 48;

    private static final int SCHEMA_VERSION = 1;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * The durable form. Kept apart from {@link Database} so the plaintext password cannot be written by
     * accident: this type only ever carries the sealed value.
     */
    private record Stored(String id, String instanceId, String name, String username, String sealedPassword,
                         String remote, String host, int port, long createdAtMillis, String engine) {

        static Stored of(Database database, SecretBox secrets) {
            return new Stored(database.id(), database.instanceId(), database.name(), database.username(),
                    secrets.seal(database.password()), database.remote(), database.host(), database.port(),
                    database.createdAtMillis(), database.engineId());
        }

        Database toDatabase(SecretBox secrets) {
            return new Database(id, instanceId, name, username, secrets.open(sealedPassword), remote, host,
                    port, createdAtMillis, engine);
        }
    }

    private final Path file;
    private final SecretBox secrets;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, Stored> byId = new LinkedHashMap<>();
    private String recoveryReport = "";

    public Databases(Path file, SecretBox secrets) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        load();
    }

    public Path file() {
        return file;
    }

    /** Anything dropped while reading the file; empty in the normal case. */
    public String recoveryReport() {
        lock.lock();
        try {
            return recoveryReport;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Builds the name MySQL will see from the server's identifier and the operator's request.
     *
     * <p>The shape is upstream's: {@code s<serverId>_<requested>}, clamped so the whole fits
     * {@value #MAX_NAME_LENGTH} characters. The panel calls this itself and hands the full result to
     * {@link #record}, which stores exactly what it is given.
     *
     * @throws IllegalArgumentException when there is no server identifier to build from
     */
    public static String nameFor(String instanceId, String requested) {
        String id = instanceId == null ? "" : instanceId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("a database belongs to a server");
        }
        String whole = "s" + id + "_" + (requested == null ? "" : requested.trim());
        return whole.length() <= MAX_NAME_LENGTH ? whole : whole.substring(0, MAX_NAME_LENGTH);
    }

    /** Every database one server owns, in the order they were created. */
    public List<Database> forInstance(String instanceId) {
        lock.lock();
        try {
            List<Database> owned = new ArrayList<>();
            for (Stored stored : byId.values()) {
                if (stored.instanceId().equals(instanceId)) {
                    owned.add(stored.toDatabase(secrets));
                }
            }
            return List.copyOf(owned);
        } finally {
            lock.unlock();
        }
    }

    /** Every database this core has allocated, across all servers. */
    public List<Database> all() {
        lock.lock();
        try {
            List<Database> every = new ArrayList<>();
            for (Stored stored : byId.values()) {
                every.add(stored.toDatabase(secrets));
            }
            return List.copyOf(every);
        } finally {
            lock.unlock();
        }
    }

    /** One database of one server, or empty when it does not exist or belongs to another server. */
    public Optional<Database> find(String instanceId, String id) {
        lock.lock();
        try {
            Stored stored = id == null ? null : byId.get(id);
            if (stored == null || !stored.instanceId().equals(instanceId)) {
                return Optional.empty();
            }
            return Optional.of(stored.toDatabase(secrets));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Remembers a database that has already been created on the MySQL server.
     *
     * <p>The name is stored exactly as given: the caller builds it with {@link #nameFor} and this method
     * does not re-derive it, so a name the panel computed is the name MySQL was told to create. A second
     * database with the same name for the same server is refused here as well as on the MySQL server, so
     * the file cannot hold two rows for one schema.
     *
     * @throws IllegalArgumentException when the server already owns a database with that name
     * @throws UncheckedIOException     when the record cannot be persisted; the in-memory state is
     *                                  rolled back so memory and disk never disagree
     */
    public Database record(String instanceId, String name, String remote, String username,
                           String password, String host, int port) {
        return record(instanceId, name, remote, username, password, host, port, DatabaseEngines.MYSQL);
    }

    /** The same, with the engine that handed it out written down. */
    public Database record(String instanceId, String name, String remote, String username,
                           String password, String host, int port, String engine) {
        String owner = instanceId == null ? "" : instanceId;
        String stored = name == null ? "" : name;
        lock.lock();
        try {
            for (Stored existing : byId.values()) {
                if (existing.instanceId().equals(owner) && existing.name().equals(stored)) {
                    throw new IllegalArgumentException("this server already has a database named <" + stored + ">");
                }
            }
            String id = newId();
            while (byId.containsKey(id)) {
                id = newId();
            }
            Database database = new Database(id, owner, stored, username, password, remote, host, port,
                    System.currentTimeMillis(), engine);
            byId.put(id, Stored.of(database, secrets));
            persistOrRollback(id, null);
            return database;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Replaces the stored password of one database after MySQL has been told about the change.
     *
     * @throws IllegalArgumentException when the id is not this server's
     * @throws UncheckedIOException     when the change cannot be persisted; the old password is put back
     */
    public Database replacePassword(String instanceId, String id, String newPassword) {
        String owner = instanceId == null ? "" : instanceId;
        lock.lock();
        try {
            Stored existing = id == null ? null : byId.get(id);
            if (existing == null || !existing.instanceId().equals(owner)) {
                throw new IllegalArgumentException("no database <" + id + "> belongs to this server");
            }
            Stored updated = new Stored(existing.id(), existing.instanceId(), existing.name(), existing.username(),
                    secrets.seal(newPassword == null ? "" : newPassword), existing.remote(), existing.host(),
                    existing.port(), existing.createdAtMillis(), existing.engine());
            byId.put(id, updated);
            persistOrRollback(id, existing);
            return updated.toDatabase(secrets);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Forgets one database. Removing an id that is not this server's is a no-op, so a repeated delete is
     * not an error the caller has to special-case.
     *
     * @throws UncheckedIOException when the removal cannot be persisted; the row is put back
     */
    public void remove(String instanceId, String id) {
        lock.lock();
        try {
            Stored existing = id == null ? null : byId.get(id);
            if (existing == null || !existing.instanceId().equals(instanceId)) {
                return;
            }
            byId.remove(id);
            persistOrRollback(id, existing);
        } finally {
            lock.unlock();
        }
    }

    private void persistOrRollback(String id, Stored previous) {
        try {
            persistLocked();
        } catch (IOException e) {
            if (previous == null) {
                byId.remove(id);
            } else {
                byId.put(id, previous);
            }
            throw new UncheckedIOException("could not save " + file.getFileName(), e);
        }
    }

    // ---------------------------------------------------------------- storage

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
            JsonElement entries = parsed.getAsJsonObject().get("databases");
            if (entries == null || entries.isJsonNull()) {
                return;
            }
            if (!entries.isJsonArray()) {
                throw new IllegalStateException("\"databases\" is not an array");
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
            Stored stored = GSON.fromJson(entry, Stored.class);
            if (stored == null || stored.id() == null || stored.instanceId() == null || stored.name() == null
                    || stored.username() == null || stored.sealedPassword() == null) {
                dropped.add("ignored an incomplete database entry");
                return;
            }
            if (byId.containsKey(stored.id())) {
                dropped.add("ignored a duplicate entry for <" + stored.id() + ">");
                return;
            }
            // Unsealing now proves the value belongs to this panel's secret file. An entry sealed with a
            // different key is one database we cannot show, never a core that refuses to start.
            stored.toDatabase(secrets);
            byId.put(stored.id(), stored);
        } catch (RuntimeException e) {
            dropped.add("dropped an unreadable database entry (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Moves an unreadable file aside instead of overwriting it: the bytes may be the only record of it. */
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
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonArray array = new JsonArray();
        for (Stored stored : byId.values()) {
            array.add(GSON.toJsonTree(stored, Stored.class));
        }
        root.add("databases", array);
        AtomicFile.write(file, GSON.toJson(root));
    }

    private static String newId() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        StringBuilder id = new StringBuilder(24);
        id.append(Long.toString(System.currentTimeMillis() % 100_000L, 36)).append('-');
        for (byte b : bytes) {
            id.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return id.toString();
    }
}
