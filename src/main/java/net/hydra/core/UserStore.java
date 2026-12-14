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
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The panel's accounts, stored the same way the instance state is: JSON, atomic write, corrupt
 * file moved aside, one bad entry never costing the others.
 *
 * <p>Two rules are enforced here rather than in the UI. A password only ever reaches the file as
 * a PBKDF2 record. And the last administrator cannot be deleted - an operator who removes their
 * own account has no way back into the panel, and no way to fix it from inside.
 */
public final class UserStore {

    public enum Role {
        ADMIN,
        USER
    }

    public record User(String id, String username, String passwordHash, Role role, long createdAt, boolean owner,
                       String email, String twoFactorSecret, List<String> recoveryCodeHashes) {
        public User {
            role = role == null ? Role.USER : role;
            email = normaliseEmail(email);
            twoFactorSecret = twoFactorSecret == null ? "" : twoFactorSecret;
            recoveryCodeHashes = recoveryCodeHashes == null ? List.of() : List.copyOf(recoveryCodeHashes);
        }

        /** An account with no two-factor secret: the state almost every account is in. */
        public User(String id, String username, String passwordHash, Role role, long createdAt, boolean owner,
                    String email) {
            this(id, username, passwordHash, role, createdAt, owner, email, "", List.of());
        }

        /** True when this account answers a second factor at sign-in. */
        public boolean hasTwoFactor() {
            return !twoFactorSecret.isEmpty();
        }

        public User withPasswordHash(String newPasswordHash) {
            return new User(id, username, newPasswordHash, role, createdAt, owner, email, twoFactorSecret,
                    recoveryCodeHashes);
        }

        public User withEmail(String newEmail) {
            return new User(id, username, passwordHash, role, createdAt, owner, newEmail, twoFactorSecret,
                    recoveryCodeHashes);
        }

        public User withTwoFactor(String sealedSecret, List<String> hashes) {
            return new User(id, username, passwordHash, role, createdAt, owner, email, sealedSecret, hashes);
        }

        /** An account that is not the configured owner and carries no email. */
        public User(String id, String username, String passwordHash, Role role, long createdAt) {
            this(id, username, passwordHash, role, createdAt, false, "");
        }

        /** An account with an owner flag but no email. */
        public User(String id, String username, String passwordHash, Role role, long createdAt, boolean owner) {
            this(id, username, passwordHash, role, createdAt, owner, "");
        }

        public boolean isAdmin() {
            return role == Role.ADMIN;
        }
    }

    /** Long enough for any real address, and never so long it breaks a column in a list. */
    private static final int MAX_EMAIL_LENGTH = 191;

    /**
     * Forgiving by design: this runs while a state file is being read, where a malformed address must
     * cost the address, not the account. Callers that take an address from a person validate it
     * strictly first.
     */
    private static String normaliseEmail(String email) {
        if (email == null) {
            return "";
        }
        String clean = email.trim().toLowerCase(java.util.Locale.ROOT);
        if (clean.length() > MAX_EMAIL_LENGTH || !looksLikeEmail(clean)) {
            return "";
        }
        return clean;
    }

    private static boolean looksLikeEmail(String email) {
        int at = email.indexOf('@');
        return at > 0 && at == email.lastIndexOf('@') && at < email.length() - 3
                && email.indexOf('.', at) > at + 1 && email.indexOf(' ') < 0;
    }

    private static String requireEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("an email address is required");
        }
        String clean = email.trim().toLowerCase(java.util.Locale.ROOT);
        if (!looksLikeEmail(clean) || clean.length() > MAX_EMAIL_LENGTH) {
            throw new IllegalArgumentException("<" + email + "> is not an email address");
        }
        return clean;
    }

    private static final Pattern USERNAME = Pattern.compile("[a-z0-9][a-z0-9_.-]{2,31}");
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int GENERATED_PASSWORD_LENGTH = 20;
    private static final int SCHEMA_VERSION = 1;
    private static final int ID_BYTES = 8;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Burned when an unknown username is tried, so the reply time does not list our accounts. */
    private static final String UNKNOWN_USER_HASH =
            PasswordHash.hash("this account does not exist", PasswordHash.DEFAULT_ITERATIONS);

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, User> byId = new LinkedHashMap<>();
    private String recoveryReport = "";

    public UserStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        load();
    }

    public static boolean isValidUsername(String username) {
        return username != null && USERNAME.matcher(username).matches();
    }

    public List<User> all() {
        lock.lock();
        try {
            return List.copyOf(byId.values());
        } finally {
            lock.unlock();
        }
    }

    public Optional<User> byId(String id) {
        lock.lock();
        try {
            return Optional.ofNullable(byId.get(id));
        } finally {
            lock.unlock();
        }
    }

    public Optional<User> byUsername(String username) {
        String clean = normaliseUsernameOrNull(username);
        if (clean == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return byId.values().stream().filter(u -> u.username().equals(clean)).findFirst();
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

    public User create(String username, String password, Role role) throws IOException {
        return create(username, "", password, role);
    }

    /** Creates an account. An empty email is allowed; a duplicate address is not. */
    public User create(String username, String email, String password, Role role) throws IOException {
        String clean = normaliseUsername(username);
        String address = email == null || email.isBlank() ? "" : requireEmail(email);
        requirePassword(password);
        lock.lock();
        try {
            if (byId.values().stream().anyMatch(u -> u.username().equals(clean))) {
                throw new IllegalArgumentException("a user named <" + clean + "> already exists");
            }
            if (!address.isEmpty() && byId.values().stream().anyMatch(u -> u.email().equals(address))) {
                throw new IllegalArgumentException("an account with that email already exists");
            }
            User user = new User(newId(), clean, PasswordHash.hash(password),
                    role == null ? Role.USER : role, System.currentTimeMillis(), false, address);
            byId.put(user.id(), user);
            persistRollingBack(user.id(), null);
            return user;
        } finally {
            lock.unlock();
        }
    }

    public Optional<User> byEmail(String email) {
        String address = normaliseEmail(email);
        if (address.isEmpty()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return byId.values().stream().filter(u -> u.email().equals(address)).findFirst();
        } finally {
            lock.unlock();
        }
    }

    /** Sets or clears an account's address. */
    public void updateEmail(String id, String email) throws IOException {
        String address = email == null || email.isBlank() ? "" : requireEmail(email);
        lock.lock();
        try {
            User existing = byId.get(id);
            if (existing == null) {
                throw new IllegalArgumentException("no user with id <" + id + ">");
            }
            if (!address.isEmpty() && byId.values().stream()
                    .anyMatch(u -> !u.id().equals(id) && u.email().equals(address))) {
                throw new IllegalArgumentException("an account with that email already exists");
            }
            User updated = existing.withEmail(address);
            byId.put(id, updated);
            persistRollingBack(id, existing);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records a confirmed two-factor secret together with the recovery codes that go with it. The secret
     * arrives already sealed: this store holds what it cannot read.
     */
    public void setTwoFactor(String id, String sealedSecret, List<String> recoveryCodeHashes) throws IOException {
        if (sealedSecret == null || sealedSecret.isBlank()) {
            throw new IllegalArgumentException("a two-factor secret is required");
        }
        if (recoveryCodeHashes == null || recoveryCodeHashes.isEmpty()) {
            throw new IllegalArgumentException("recovery codes are required with a two-factor secret");
        }
        lock.lock();
        try {
            User existing = byId.get(id);
            if (existing == null) {
                throw new IllegalArgumentException("no user with id <" + id + ">");
            }
            User updated = existing.withTwoFactor(sealedSecret, recoveryCodeHashes);
            byId.put(id, updated);
            persistRollingBack(id, existing);
        } finally {
            lock.unlock();
        }
    }

    /** Turns two-factor off, which also throws the recovery codes away. */
    public void clearTwoFactor(String id) throws IOException {
        lock.lock();
        try {
            User existing = byId.get(id);
            if (existing == null) {
                throw new IllegalArgumentException("no user with id <" + id + ">");
            }
            User updated = existing.withTwoFactor("", List.of());
            byId.put(id, updated);
            persistRollingBack(id, existing);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Spends a recovery code. A code works exactly once: a stolen backup of the sheet is worth one
     * sign-in, not a permanent key.
     *
     * @return true when the code belonged to this account, in which case it is now used up
     */
    public boolean consumeRecoveryCode(String id, String typedCode) throws IOException {
        String hash = RecoveryCodes.hash(typedCode);
        lock.lock();
        try {
            User existing = byId.get(id);
            if (existing == null || !existing.hasTwoFactor() || !existing.recoveryCodeHashes().contains(hash)) {
                return false;
            }
            List<String> remaining = new java.util.ArrayList<>(existing.recoveryCodeHashes());
            remaining.remove(hash);
            User updated = existing.withTwoFactor(existing.twoFactorSecret(), remaining);
            byId.put(id, updated);
            persistRollingBack(id, existing);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** The account behind an identifier: the username always, the email only when it is enabled. */
    public Optional<User> byIdentifier(String identifier, boolean allowEmail) {
        Optional<User> byName = byUsername(identifier);
        if (byName.isPresent() || !allowEmail) {
            return byName;
        }
        return byEmail(identifier);
    }

    /** Verifies a password against an account that has already been resolved. */
    public boolean verify(User user, String password) {
        if (user == null || password == null) {
            return false;
        }
        if (!PasswordHash.verify(password, user.passwordHash())) {
            return false;
        }
        return true;
    }

    public boolean verifyCredentials(String username, String password) {
        if (password == null) {
            return false;
        }
        User user = byUsername(username).orElse(null);
        if (user == null) {
            PasswordHash.verify(password, UNKNOWN_USER_HASH);
            return false;
        }
        return PasswordHash.verify(password, user.passwordHash());
    }

    public void changePassword(String id, String password) throws IOException {
        requirePassword(password);
        lock.lock();
        try {
            User existing = byId.get(id);
            if (existing == null) {
                throw new IllegalArgumentException("no user with id <" + id + ">");
            }
            User updated = existing.withPasswordHash(PasswordHash.hash(password));
            byId.put(id, updated);
            persistRollingBack(id, existing);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Brings the account named in the configuration into line with it: created on a fresh install,
     * promoted to administrator if it exists, and given the configured password when the
     * configured password no longer matches.
     *
     * <p>Idempotent by design - a matching password does not rewrite the stored hash, so a restart
     * does not churn the file, and the plaintext in the configuration can be blanked afterwards.
     *
     * <p>The password is applied when the account is <em>claimed</em> as the owner: when it is created, or
     * when an account that already exists (somebody registered that name) is promoted. After that the stored
     * hash is the truth and this method never touches it again - otherwise a restart would silently undo a
     * password change made in the panel, which is the one action a person takes when they think their
     * password has leaked.
     */
    public User ensureOwner(String username, String password) throws IOException {
        return ensureOwner(username, "", password);
    }

    /** The same, with the address the operator wrote into the configuration. */
    public User ensureOwner(String username, String email, String password) throws IOException {
        String clean = normaliseUsername(username);
        String address = email == null || email.isBlank() ? "" : requireEmail(email);
        requirePassword(password);
        lock.lock();
        try {
            User existing = byId.values().stream().filter(u -> u.username().equals(clean)).findFirst().orElse(null);
            if (existing == null) {
                User created = new User(newId(), clean, PasswordHash.hash(password), Role.ADMIN,
                        System.currentTimeMillis(), true, address);
                byId.put(created.id(), created);
                persistRollingBack(created.id(), null);
                return created;
            }
            boolean claiming = !existing.owner() || !existing.isAdmin();
            String keptEmail = address.isEmpty() ? existing.email() : address;
            if (!claiming && keptEmail.equals(existing.email())) {
                return existing;
            }
            User updated = new User(existing.id(), existing.username(),
                    claiming ? PasswordHash.hash(password) : existing.passwordHash(),
                    Role.ADMIN, existing.createdAt(), true, keptEmail,
                    existing.twoFactorSecret(), existing.recoveryCodeHashes());
            byId.put(existing.id(), updated);
            persistRollingBack(existing.id(), existing);
            return updated;
        } finally {
            lock.unlock();
        }
    }

    /** Replaces the password with a fresh generated one, which is returned once and never stored. */
    public String resetPassword(String id) throws IOException {
        String generated = PasswordHash.generate(GENERATED_PASSWORD_LENGTH);
        changePassword(id, generated);
        return generated;
    }

    public void delete(String id) throws IOException {
        lock.lock();
        try {
            User existing = byId.get(id);
            if (existing == null) {
                return;
            }
            if (existing.owner()) {
                throw new IllegalStateException(
                        "the account named in the configuration cannot be deleted; rename it there instead");
            }
            if (existing.isAdmin() && adminCount() <= 1) {
                throw new IllegalStateException(
                        "the last administrator cannot be deleted; the panel would be unreachable");
            }
            byId.remove(id);
            persistRollingBack(id, existing);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Creates the first administrator on a fresh install and returns the generated password so
     * the launcher can print it to the console the hosting panel shows. An installation that
     * already has an account is left alone.
     */
    public Optional<String> bootstrapAdminIfEmpty() throws IOException {
        lock.lock();
        try {
            if (!byId.isEmpty()) {
                return Optional.empty();
            }
            String password = PasswordHash.generate(GENERATED_PASSWORD_LENGTH);
            User admin = new User(newId(), "admin", PasswordHash.hash(password), Role.ADMIN,
                    System.currentTimeMillis());
            byId.put(admin.id(), admin);
            persistRollingBack(admin.id(), null);
            return Optional.of(password);
        } finally {
            lock.unlock();
        }
    }

    private int adminCount() {
        return (int) byId.values().stream().filter(User::isAdmin).count();
    }

    private void requirePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                    "a password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
    }

    private static String normaliseUsername(String username) {
        String clean = normaliseUsernameOrNull(username);
        if (clean == null) {
            throw new IllegalArgumentException("a username must be 3 to 32 characters of a-z, 0-9, "
                    + "dot, dash or underscore");
        }
        return clean;
    }

    private static String normaliseUsernameOrNull(String username) {
        if (username == null) {
            return null;
        }
        String clean = username.trim().toLowerCase(java.util.Locale.ROOT);
        return isValidUsername(clean) ? clean : null;
    }

    /** Persists the current state; on failure the previous value is put back, so memory and disk agree. */
    private void persistRollingBack(String id, User previous) throws IOException {
        try {
            persist();
        } catch (IOException e) {
            if (previous == null) {
                byId.remove(id);
            } else {
                byId.put(id, previous);
            }
            throw e;
        }
    }

    private void persist() throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("version", SCHEMA_VERSION);
        JsonArray users = new JsonArray();
        for (User user : byId.values()) {
            users.add(GSON.toJsonTree(user, User.class));
        }
        root.add("users", users);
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
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                throw new IllegalStateException("top level is not a JSON object");
            }
            JsonElement entries = parsed.getAsJsonObject().get("users");
            if (entries == null || entries.isJsonNull()) {
                return;
            }
            if (!entries.isJsonArray()) {
                throw new IllegalStateException("\"users\" is not an array");
            }
            for (JsonElement entry : entries.getAsJsonArray()) {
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
            User user = GSON.fromJson(entry, User.class);
            if (user == null || user.id() == null || user.id().isBlank()) {
                dropped.add("ignored an account without an id");
                return;
            }
            if (!isValidUsername(user.username())) {
                dropped.add("dropped an account with an unusable name <" + user.username() + ">");
                return;
            }
            if (user.passwordHash() == null || user.passwordHash().isBlank()) {
                dropped.add("dropped account <" + user.username() + "> because it has no password record");
                return;
            }
            if (byId.containsKey(user.id())
                    || byId.values().stream().anyMatch(u -> u.username().equals(user.username()))) {
                dropped.add("ignored a duplicate account <" + user.username() + ">");
                return;
            }
            byId.put(user.id(), user);
        } catch (RuntimeException e) {
            dropped.add("dropped an unreadable account entry (" + e.getClass().getSimpleName() + ")");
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

    private static String newId() {
        byte[] bytes = new byte[ID_BYTES];
        RANDOM.nextBytes(bytes);
        StringBuilder id = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            id.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return id.toString();
    }
}
