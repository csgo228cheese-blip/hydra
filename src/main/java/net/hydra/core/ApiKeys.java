package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The keys a person's scripts present instead of a browser session.
 *
 * <p>A key is what the panel's own "API Credentials" screen creates, and what makes this core usable
 * from outside the browser at all: the client API takes {@code Authorization: Bearer <key>} on the
 * same port as the interface, so there is no second listener to expose and no second thing to
 * secure. The two are told apart by the token itself, not by where the request arrives.
 *
 * <p>The rules that make a leaked key survivable are all here:
 * <ul>
 *   <li>only a SHA-256 digest of the secret is stored - the file is worthless to a reader;</li>
 *   <li>a key can be revoked by its identifier, and revocation is immediate;</li>
 *   <li>an optional list of addresses or CIDR ranges limits where the key may be used from;</li>
 *   <li>the last time it was used is recorded, so an unused key is visibly unused.</li>
 * </ul>
 *
 * <p>The token is the identifier followed by the secret, which is what the interface shows once and
 * what a script sends. Splitting it this way means a lookup is one map hit, and a comparison is still
 * constant-time over the secret.
 */
public final class ApiKeys {

    /** What a key looks like after it has been stored: never the secret. */
    public record Key(String identifier, String userId, String description, List<String> allowedIps,
                      long createdAtMillis, long lastUsedAtMillis) {

        public boolean hasAddressRestriction() {
            return allowedIps != null && !allowedIps.isEmpty();
        }
    }

    /** A key that has just been made, with the one copy of its token that will ever exist. */
    public record Created(Key key, String token) {
    }

    /** The result of presenting a token: which key it was, and whether this address may use it. */
    public record Check(Key key, boolean addressAllowed) {
    }

    /** The interface refuses more than this per account, and so do we. */
    public static final int MAX_PER_USER = 25;

    /** Pterodactyl's own layout: {@code ptlc_} plus eleven characters makes a sixteen-character identifier. */
    private static final String PREFIX = "ptlc_";
    private static final int IDENTIFIER_LENGTH = 16;
    private static final int SECRET_LENGTH = 32;

    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    /** A key used every second must not rewrite the file every second. */
    private static final long TOUCH_PERSIST_MILLIS = 30_000L;

    private static final int MAX_DESCRIPTION_LENGTH = 250;
    private static final int MAX_ADDRESSES = 50;

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:]{2,45}");

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The stored form. A separate type so the secret digest can never leak through {@link Key}. */
    private record Stored(String identifier, String userId, String description, List<String> allowedIps,
                          String hash, long createdAtMillis, long lastUsedAtMillis) {

        Key toKey() {
            return new Key(identifier, userId, description,
                    allowedIps == null ? List.of() : List.copyOf(allowedIps), createdAtMillis, lastUsedAtMillis);
        }
    }

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, Stored> keys = new LinkedHashMap<>();
    private long lastPersistedAt;
    private String recoveryReport = "";

    public ApiKeys(Path file) {
        this.file = file.toAbsolutePath().normalize();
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
     * Creates a key for an account.
     *
     * @param allowedIps addresses or CIDR ranges the key may be used from; empty means anywhere
     * @throws IllegalArgumentException when the description or an address is not usable, or the
     *                                  account already has {@value #MAX_PER_USER} keys
     */
    public Created create(String userId, String description, List<String> allowedIps, long nowMillis)
            throws IOException {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("a key belongs to an account");
        }
        String memo = description == null ? "" : description.trim();
        if (memo.length() < 4) {
            throw new IllegalArgumentException("a description of at least 4 characters is required");
        }
        if (memo.length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("a description may not be longer than " + MAX_DESCRIPTION_LENGTH
                    + " characters");
        }
        List<String> addresses = normaliseAddresses(allowedIps);

        lock.lock();
        try {
            long owned = keys.values().stream().filter(key -> key.userId().equals(userId)).count();
            if (owned >= MAX_PER_USER) {
                throw new IllegalArgumentException("this account already has " + MAX_PER_USER + " API keys");
            }
            String identifier = newIdentifier();
            while (keys.containsKey(identifier)) {
                identifier = newIdentifier();
            }
            String secret = random(SECRET_LENGTH);
            Stored stored = new Stored(identifier, userId, memo, addresses, hash(secret), nowMillis, 0L);
            keys.put(identifier, stored);
            persistLocked();
            lastPersistedAt = nowMillis;
            return new Created(stored.toKey(), identifier + secret);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The key a token belongs to, or empty when no key we issued has that identifier and secret.
     *
     * <p>A validated key that is not allowed from {@code remoteAddress} is still returned - the caller
     * has to know which key was refused, to log it and to tell the person what to fix.
     */
    public Optional<Check> verify(String token, String remoteAddress, long nowMillis) {
        if (token == null) {
            return Optional.empty();
        }
        String trimmed = token.trim();
        if (!trimmed.startsWith(PREFIX) || trimmed.length() != IDENTIFIER_LENGTH + SECRET_LENGTH) {
            return Optional.empty();
        }
        String identifier = trimmed.substring(0, IDENTIFIER_LENGTH);
        String secret = trimmed.substring(IDENTIFIER_LENGTH);

        lock.lock();
        try {
            Stored stored = keys.get(identifier);
            if (stored == null) {
                return Optional.empty();
            }
            if (!MessageDigest.isEqual(stored.hash().getBytes(StandardCharsets.UTF_8),
                    hash(secret).getBytes(StandardCharsets.UTF_8))) {
                return Optional.empty();
            }
            boolean allowed = stored.allowedIps() == null || stored.allowedIps().isEmpty()
                    || stored.allowedIps().stream().anyMatch(range -> addressMatches(range, remoteAddress));
            boolean firstUse = stored.lastUsedAtMillis() == 0L;
            if (allowed && (firstUse || nowMillis - stored.lastUsedAtMillis() > 1_000L)) {
                Stored touched = new Stored(stored.identifier(), stored.userId(), stored.description(),
                        stored.allowedIps(), stored.hash(), stored.createdAtMillis(), nowMillis);
                keys.put(identifier, touched);
                // The first use is written at once - "never used" has to stop being true as soon as it is
                // not - and later ones are rate limited, so a busy key does not rewrite the file constantly.
                if (firstUse || nowMillis - lastPersistedAt > TOUCH_PERSIST_MILLIS) {
                    persistQuietlyLocked(nowMillis);
                }
                return Optional.of(new Check(touched.toKey(), true));
            }
            return Optional.of(new Check(stored.toKey(), allowed));
        } finally {
            lock.unlock();
        }
    }

    /** Every key one account owns, oldest first. */
    public List<Key> list(String userId) {
        lock.lock();
        try {
            List<Key> owned = new ArrayList<>();
            for (Stored stored : keys.values()) {
                if (stored.userId().equals(userId)) {
                    owned.add(stored.toKey());
                }
            }
            return List.copyOf(owned);
        } finally {
            lock.unlock();
        }
    }

    /** Revokes one key. Removing an identifier that is not this account's is a no-op, not an error. */
    public boolean revoke(String userId, String identifier) throws IOException {
        if (identifier == null) {
            return false;
        }
        lock.lock();
        try {
            Stored stored = keys.get(identifier);
            if (stored == null || !stored.userId().equals(userId)) {
                return false;
            }
            keys.remove(identifier);
            persistLocked();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Revokes every key of an account; used when an account goes away. */
    public int revokeAll(String userId) throws IOException {
        lock.lock();
        try {
            List<String> doomed = keys.values().stream()
                    .filter(key -> key.userId().equals(userId))
                    .map(Stored::identifier)
                    .toList();
            if (doomed.isEmpty()) {
                return 0;
            }
            doomed.forEach(keys::remove);
            persistLocked();
            return doomed.size();
        } finally {
            lock.unlock();
        }
    }

    /** How many keys exist at all, for the startup banner. */
    public int size() {
        lock.lock();
        try {
            return keys.size();
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- addresses

    /**
     * True when {@code address} is inside {@code range}, which may be a single address or CIDR.
     *
     * <p>Deliberately literal: only dotted-quad IPv4 and IPv6 literals are parsed. A hostname here
     * would mean a DNS lookup on the request path, which is a way to make the panel wait on someone
     * else's server, so it is refused when the key is created instead.
     */
    public static boolean addressMatches(String range, String address) {
        if (range == null || address == null) {
            return false;
        }
        Parsed target = parseAddress(address.trim());
        Parsed network = parseRange(range.trim());
        if (target == null || network == null || target.bytes.length != network.bytes.length) {
            return false;
        }
        int bits = network.prefix;
        int whole = bits / 8;
        for (int i = 0; i < whole; i++) {
            if (target.bytes[i] != network.bytes[i]) {
                return false;
            }
        }
        int remainder = bits % 8;
        if (remainder == 0) {
            return true;
        }
        int mask = 0xFF << (8 - remainder);
        return (target.bytes[whole] & mask) == (network.bytes[whole] & mask);
    }

    private record Parsed(byte[] bytes, int prefix) {
    }

    private static Parsed parseRange(String value) {
        int slash = value.indexOf('/');
        if (slash < 0) {
            Parsed single = parseAddress(value);
            return single == null ? null : new Parsed(single.bytes, single.bytes.length * 8);
        }
        Parsed base = parseAddress(value.substring(0, slash));
        if (base == null) {
            return null;
        }
        int bits;
        try {
            bits = Integer.parseInt(value.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return null;
        }
        if (bits < 0 || bits > base.bytes.length * 8) {
            return null;
        }
        return new Parsed(base.bytes, bits);
    }

    private static Parsed parseAddress(String value) {
        if (value == null || value.isEmpty() || value.length() > 45) {
            return null;
        }
        boolean ipv4 = IPV4.matcher(value).matches();
        boolean ipv6 = !ipv4 && value.indexOf(':') >= 0 && IPV6.matcher(value).matches();
        if (!ipv4 && !ipv6) {
            return null;
        }
        try {
            return new Parsed(InetAddress.getByName(value).getAddress(), 0);
        } catch (IOException e) {
            return null;
        }
    }

    private static List<String> normaliseAddresses(List<String> allowedIps) {
        if (allowedIps == null) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>();
        for (String raw : allowedIps) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String value = raw.trim();
            if (parseRange(value) == null) {
                throw new IllegalArgumentException("<" + value + "> is not an IP address or CIDR range");
            }
            if (!cleaned.contains(value)) {
                cleaned.add(value);
            }
        }
        if (cleaned.size() > MAX_ADDRESSES) {
            throw new IllegalArgumentException("at most " + MAX_ADDRESSES + " addresses may be listed");
        }
        return List.copyOf(cleaned);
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
            JsonElement entries = parsed.getAsJsonObject().get("keys");
            if (entries == null || entries.isJsonNull()) {
                return;
            }
            if (!entries.isJsonArray()) {
                throw new IllegalStateException("\"keys\" is not an array");
            }
            JsonArray array = entries.getAsJsonArray();
            for (JsonElement entry : array) {
                readEntry(entry, dropped);
            }
        } catch (RuntimeException e) {
            Path quarantine = file.resolveSibling(file.getFileName() + ".corrupt");
            try {
                Files.move(file, quarantine, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                recoveryReport = file.getFileName() + " is unreadable (moved to " + quarantine.getFileName()
                        + "): " + e.getMessage();
            } catch (IOException moveFailure) {
                recoveryReport = file.getFileName() + " is unreadable: " + e.getMessage();
            }
            return;
        }
        if (!dropped.isEmpty()) {
            recoveryReport = file.getFileName() + ": " + String.join("; ", dropped);
        }
    }

    private void readEntry(JsonElement entry, List<String> dropped) {
        try {
            Stored stored = GSON.fromJson(entry, Stored.class);
            if (stored == null || stored.identifier() == null || stored.hash() == null || stored.userId() == null) {
                dropped.add("ignored an incomplete key entry");
                return;
            }
            keys.put(stored.identifier(), stored);
        } catch (RuntimeException e) {
            dropped.add("dropped an unreadable key entry (" + e.getClass().getSimpleName() + ")");
        }
    }

    private void persistLocked() throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        JsonArray array = new JsonArray();
        for (Stored stored : keys.values()) {
            array.add(GSON.toJsonTree(stored, Stored.class));
        }
        root.add("keys", array);
        AtomicFile.write(file, GSON.toJson(root));
    }

    private void persistQuietlyLocked(long nowMillis) {
        try {
            persistLocked();
        } catch (IOException e) {
            // Recording that a key was used is not worth failing the request it was used for.
        }
        lastPersistedAt = nowMillis;
    }

    // ---------------------------------------------------------------- tokens

    private static String newIdentifier() {
        return PREFIX + random(IDENTIFIER_LENGTH - PREFIX.length());
    }

    private static String random(int length) {
        StringBuilder token = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            token.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return token.toString();
    }

    /** Hex SHA-256 of the secret; the only form of it that is ever stored. */
    static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("this JVM has no SHA-256", e);
        }
    }
}