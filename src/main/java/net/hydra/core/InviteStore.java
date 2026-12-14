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
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Invitation codes. Registration is closed by default: without a code from an administrator,
 * nobody creates an account.
 *
 * <p>A code can be single-use or reusable, can expire, and can carry the access it grants - which
 * servers and which permissions - so the owner hands out "lobby, console only" instead of inviting
 * someone and remembering to set their permissions afterwards.
 *
 * <p>Consuming a code is atomic: the check and the increment happen under one lock, so a
 * single-use code cannot admit two people who register at the same moment.
 *
 * <p>Every refusal - unknown, revoked, expired, exhausted - reports the same message. Distinguishing
 * them would let a stranger probe which codes exist.
 */
public final class InviteStore {

    public record Invite(String code, String createdBy, long createdAt, long expiresAtMillis, int maxUses,
                         int uses, boolean revoked, List<String> instanceIds, Set<Permission> permissions) {

        public Invite {
            instanceIds = instanceIds == null ? List.of() : List.copyOf(instanceIds);
            permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        }

        /** {@code maxUses == 0} means "as many as you like"; {@code expiresAtMillis == 0} means "never". */
        public boolean isUsable(long nowMillis) {
            if (revoked) {
                return false;
            }
            if (expiresAtMillis > 0 && nowMillis >= expiresAtMillis) {
                return false;
            }
            return maxUses == 0 || uses < maxUses;
        }

        public Invite used() {
            return new Invite(code, createdBy, createdAt, expiresAtMillis, maxUses, uses + 1, revoked,
                    instanceIds, permissions);
        }

        public int remainingUses() {
            return maxUses == 0 ? Integer.MAX_VALUE : Math.max(0, maxUses - uses);
        }
    }

    /** The one message every refusal produces. */
    public static final String UNUSABLE = "this invite code cannot be used";

    static final int CODE_LENGTH = 20;

    private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
    private static final int SCHEMA_VERSION = 1;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, Invite> invites = new LinkedHashMap<>();
    private String recoveryReport = "";

    public InviteStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        load();
    }

    public static boolean isValidCodeFormat(String code) {
        if (code == null || code.length() != CODE_LENGTH) {
            return false;
        }
        for (char c : code.toCharArray()) {
            if (ALPHABET.indexOf(c) < 0) {
                return false;
            }
        }
        return true;
    }

    public List<Invite> all() {
        lock.lock();
        try {
            return List.copyOf(invites.values());
        } finally {
            lock.unlock();
        }
    }

    public Optional<Invite> byCode(String code) {
        String clean = normalise(code);
        if (clean == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(invites.get(clean));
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

    /**
     * Creates a code.
     *
     * @param createdBy     the administrator's user id
     * @param maxUses       0 for unlimited, otherwise how many registrations it admits
     * @param ttl           how long it stays valid; {@link Duration#ZERO} for no expiry
     * @param instanceIds   servers the new account may see
     * @param permissions   what it may do on them
     */
    public Invite create(String createdBy, int maxUses, Duration ttl, List<String> instanceIds,
                         Set<Permission> permissions) throws IOException {
        if (maxUses < 0) {
            throw new IllegalArgumentException("maxUses must not be negative");
        }
        Objects.requireNonNull(ttl, "ttl");
        long now = System.currentTimeMillis();
        long expiresAt = ttl.isZero() ? 0L : now + ttl.toMillis();
        lock.lock();
        try {
            String code = newCode();
            Invite invite = new Invite(code, createdBy == null ? "" : createdBy, now, expiresAt, maxUses, 0, false,
                    instanceIds, permissions);
            invites.put(code, invite);
            persistRollingBack(code, null);
            return invite;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Consumes one use of a code and returns it as it now stands.
     *
     * @throws IllegalArgumentException for every reason a code cannot be used, with one message
     */
    public Invite consume(String code, long nowMillis) throws IOException {
        String clean = normalise(code);
        lock.lock();
        try {
            Invite invited = clean == null ? null : invites.get(clean);
            if (invited == null || !invited.isUsable(nowMillis)) {
                throw new IllegalArgumentException(UNUSABLE);
            }
            Invite used = invited.used();
            invites.put(clean, used);
            persistRollingBack(clean, invited);
            return used;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns one use of a code, for a registration that failed after consuming it.
     *
     * <p>The alternative - a failed sign-up burning an invitation - makes the owner issue a new code
     * every time somebody mistypes their password.
     */
    public void giveBack(String code) throws IOException {
        String clean = normalise(code);
        if (clean == null) {
            return;
        }
        lock.lock();
        try {
            Invite existing = invites.get(clean);
            if (existing == null || existing.uses() <= 0) {
                return;
            }
            Invite returned = new Invite(existing.code(), existing.createdBy(), existing.createdAt(),
                    existing.expiresAtMillis(), existing.maxUses(), existing.uses() - 1, existing.revoked(),
                    existing.instanceIds(), existing.permissions());
            invites.put(clean, returned);
            persistRollingBack(clean, existing);
        } finally {
            lock.unlock();
        }
    }

    /** Marks a code unusable. Revoking twice, or revoking something unknown, is not an error. */
    public void revoke(String code) throws IOException {
        String clean = normalise(code);
        if (clean == null) {
            return;
        }
        lock.lock();
        try {
            Invite existing = invites.get(clean);
            if (existing == null || existing.revoked()) {
                return;
            }
            Invite revoked = new Invite(existing.code(), existing.createdBy(), existing.createdAt(),
                    existing.expiresAtMillis(), existing.maxUses(), existing.uses(), true,
                    existing.instanceIds(), existing.permissions());
            invites.put(clean, revoked);
            persistRollingBack(clean, existing);
        } finally {
            lock.unlock();
        }
    }

    private String newCode() {
        String code;
        do {
            StringBuilder builder = new StringBuilder(CODE_LENGTH);
            for (int i = 0; i < CODE_LENGTH; i++) {
                builder.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
            code = builder.toString();
        } while (invites.containsKey(code));
        return code;
    }

    private static String normalise(String code) {
        if (code == null) {
            return null;
        }
        String clean = code.trim().toLowerCase(Locale.ROOT);
        return isValidCodeFormat(clean) ? clean : null;
    }

    private void persistRollingBack(String code, Invite previous) throws IOException {
        try {
            persist();
        } catch (IOException e) {
            if (previous == null) {
                invites.remove(code);
            } else {
                invites.put(code, previous);
            }
            throw e;
        }
    }

    private void persist() throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonArray array = new JsonArray();
        for (Invite invite : invites.values()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("code", invite.code());
            entry.addProperty("createdBy", invite.createdBy());
            entry.addProperty("createdAt", invite.createdAt());
            entry.addProperty("expiresAt", invite.expiresAtMillis());
            entry.addProperty("maxUses", invite.maxUses());
            entry.addProperty("uses", invite.uses());
            entry.addProperty("revoked", invite.revoked());
            JsonArray instances = new JsonArray();
            invite.instanceIds().forEach(instances::add);
            entry.add("instances", instances);
            JsonArray permissions = new JsonArray();
            invite.permissions().stream().map(Permission::wire).sorted().forEach(permissions::add);
            entry.add("permissions", permissions);
            array.add(entry);
        }
        root.add("invites", array);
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
            JsonArray array = root.getAsJsonArray("invites");
            if (array == null) {
                return;
            }
            for (var entry : array) {
                try {
                    JsonObject object = entry.getAsJsonObject();
                    String code = object.get("code").getAsString();
                    String clean = normalise(code);
                    if (clean == null) {
                        dropped.add("dropped an invite with an unusable code");
                        continue;
                    }
                    if (invites.containsKey(clean)) {
                        dropped.add("ignored a duplicate invite code");
                        continue;
                    }
                    List<String> instances = new ArrayList<>();
                    if (object.has("instances")) {
                        object.getAsJsonArray("instances").forEach(i -> instances.add(i.getAsString()));
                    }
                    List<String> names = new ArrayList<>();
                    if (object.has("permissions")) {
                        object.getAsJsonArray("permissions").forEach(p -> names.add(p.getAsString()));
                    }
                    Set<Permission> permissions = Permission.parseAll(names);
                    if (permissions.size() != names.size()) {
                        dropped.add("ignored unknown permissions on an invite");
                    }
                    invites.put(clean, new Invite(clean,
                            object.has("createdBy") ? object.get("createdBy").getAsString() : "",
                            object.has("createdAt") ? object.get("createdAt").getAsLong() : 0L,
                            object.has("expiresAt") ? object.get("expiresAt").getAsLong() : 0L,
                            object.has("maxUses") ? object.get("maxUses").getAsInt() : 0,
                            object.has("uses") ? object.get("uses").getAsInt() : 0,
                            object.has("revoked") && object.get("revoked").getAsBoolean(),
                            instances, permissions));
                } catch (RuntimeException e) {
                    dropped.add("dropped an unreadable invite entry (" + e.getClass().getSimpleName() + ")");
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
}