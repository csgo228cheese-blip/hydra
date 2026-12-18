package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Everything the core needs to know about itself.
 *
 * <p>Two sources feed it, and the precedence matters. The hosting panel decides which port
 * faces the internet and how much memory the container has - those arrive as environment
 * variables and cannot be argued with. The operator decides the rest (the daemon port, the
 * node credentials, which extra ports were bought) and that part is persisted.
 *
 * <p>{@link #memoryLimitMb()} is the container's memory, and it is the number that stops the
 * operator from configuring ten servers of 4 GB each inside a 2 GB box: the core sums the
 * running instances' limits against it and refuses to start one more.
 */
public record CoreConfig(
        String listenHost,
        int listenPort,
        int primaryPort,
        int memoryLimitMb,
        List<Integer> ownedPorts,
        String panelUrl,
        String nodeToken,
        Owner owner,
        Email email,
        String publicAddress,
        Database database,
        // Whether this core updates itself from its published releases without being asked.
        boolean autoUpdate,
        // Whether the one check at startup happens at all.
        boolean updateCheck,
        // Minutes between checks in the background; 0 means never.
        int updateIntervalMinutes) {

    /**
     * Whether accounts carry an email address at all, and how mail leaves this panel.
     *
     * <p>Off by default, and deliberately: an email means a mail server, deliverability, and an
     * address every user has to have. The identifier here is the username, which is unique and needs
     * nothing else. Turning this on makes an address part of an account, lets people sign in with
     * either their name or their address, and makes "forgot your password" possible at all - a reset
     * link has to be delivered somewhere.
     */
    public record Email(boolean enabled, Smtp smtp) {

        public static final Email DISABLED = new Email(false);

        /** Configuration that predates the mail settings. */
        public Email(boolean enabled) {
            this(enabled, Smtp.NONE);
        }

        public Email {
            smtp = smtp == null ? Smtp.NONE : smtp;
        }

        public boolean isDisabled() {
            return !enabled;
        }

        /** True when a reset link could actually be delivered. */
        public boolean canSendMail() {
            return enabled && smtp.isConfigured();
        }
    }

    /**
     * The mailbox the panel sends from. Kept as plain settings rather than a provider integration: an
     * SMTP host and a password are what an operator has, and nothing here needs an API key.
     */
    public record Smtp(String host, int port, String username, String password, String from, String fromName,
                       Security security) {

        public static final Smtp NONE = new Smtp("", 0, "", "", "", "", Security.STARTTLS);

        /** How the connection is protected. NONE is for a relay on the same machine. */
        public enum Security {
            STARTTLS,
            SSL,
            NONE
        }

        public Smtp {
            host = host == null ? "" : host.trim();
            username = username == null ? "" : username.trim();
            password = password == null ? "" : password;
            from = from == null ? "" : from.trim();
            fromName = fromName == null || fromName.isBlank() ? "HYDRA" : fromName.trim();
            security = security == null ? Security.STARTTLS : security;
            if (!host.isEmpty() && (port < 1 || port > 65535)) {
                throw new IllegalArgumentException("the mail port must be within 1..65535, was " + port);
            }
        }

        public boolean isConfigured() {
            return !host.isEmpty() && !from.isEmpty();
        }

        public boolean needsAuthentication() {
            return !username.isEmpty();
        }
    }

    /**
     * Where this core's MySQL/MariaDB administration account lives, and how the databases it hands to
     * servers are advertised.
     *
     * <p>Kept inside the core's own configuration rather than in the state file because it is a property
     * of the installation, not of any one server: every database this core can create is created on this
     * one host with this one administrator. An empty host means the feature is off, and then the panel
     * serves everything else and refuses to allocate databases - a core that cannot reach MySQL must
     * still boot.
     *
     * <p>{@link #mode} names which of the two servers this is. The default, {@value #MODE_EXTERNAL}, is the
     * host an operator runs and points this core at. {@value #MODE_LOCAL} means the core provisions and
     * runs its own MariaDB inside the volume (see {@link LocalMariaDb}) and needs no host at all. Local
     * mode is opt-in and an absent mode is external on purpose: an implicit local mode would provision an
     * eighty-seven-megabyte daemon for every installation that never asked for one.
     *
     * <p>{@link #publicHost} and {@link #publicPort} are what an operator is told to connect to, which is
     * not always what this core connects to: the core may reach MySQL over a private network on a port
     * that is not the one published for the game servers. Both are optional; when they are blank or zero
     * the advertised value is derived from the core's own public address and the right port - the named
     * host's own in external mode, the local server's in local mode - so an installation does not have to
     * state the same address twice. The derivation is applied when the record is built rather than when it
     * is read: a record whose accessors disagree with its components cannot be serialised by Gson and
     * compared for equality at the same time.
     */
    public record Database(String host, int port, String username, String password, int limitPerServer,
                           String publicHost, int publicPort, String mode, int localPort) {

        /** MySQL's own default port, and the port assumed when the configuration leaves it unset. */
        public static final int DEFAULT_PORT = 3306;

        /** Upstream's own per-server allowance when a client asks for one more database than it may have. */
        public static final int DEFAULT_LIMIT_PER_SERVER = 3;

        /** The port {@link LocalMariaDb} listens on when the configuration leaves it unset. */
        public static final int DEFAULT_LOCAL_PORT = 3306;

        /** The core connects to a MySQL/MariaDB host an operator runs. The mode an absent field means. */
        public static final String MODE_EXTERNAL = "external";

        /** The core provisions and runs its own MariaDB; no host is named. */
        public static final String MODE_LOCAL = "local";

        /** What this core runs with before an operator points it at a MySQL server. */
        public static final Database DISABLED = new Database("", DEFAULT_PORT, "", "", DEFAULT_LIMIT_PER_SERVER,
                "", 0, MODE_EXTERNAL, DEFAULT_LOCAL_PORT);

        public Database {
            host = host == null ? "" : host.trim();
            username = username == null ? "" : username.trim();
            password = password == null ? "" : password;
            publicHost = publicHost == null ? "" : publicHost.trim();
            // A string rather than an enum, and lower-cased on the way in: Gson turns an unknown enum constant
            // into null without a word, so `"mode": "LOCAL"` would deserialize to null and then mean "off" - 
            // an installation that quietly keeps somebody else's database host. A string can be validated,
            // and every other value is refused where it enters.
            mode = normaliseMode(mode);
            port = port == 0 ? DEFAULT_PORT : port;
            requirePort(port, "the database port");
            localPort = localPort == 0 ? DEFAULT_LOCAL_PORT : localPort;
            requirePort(localPort, "the local database port");
            if (limitPerServer < 1) {
                limitPerServer = DEFAULT_LIMIT_PER_SERVER;
            }
            if (publicPort == 0) {
                publicPort = MODE_LOCAL.equals(mode) ? localPort : port;
            } else {
                requirePort(publicPort, "the published database port");
            }
            if (MODE_LOCAL.equals(mode) && !host.isEmpty()) {
                throw new IllegalArgumentException("the database section names host <" + host
                        + "> and asks for mode \"local\"; a core cannot run its own server and be pointed at"
                        + " somebody else's at once");
            }
        }

        private static String normaliseMode(String raw) {
            if (raw == null || raw.isBlank()) {
                return MODE_EXTERNAL;
            }
            String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (MODE_LOCAL.equals(value) || MODE_EXTERNAL.equals(value)) {
                return value;
            }
            throw new IllegalArgumentException("the database mode is <" + raw.trim() + ">, and this core knows"
                    + " only \"" + MODE_EXTERNAL + "\" and \"" + MODE_LOCAL + "\"");
        }

        private static void requirePort(int value, String what) {
            if (value < 1 || value > 65535) {
                throw new IllegalArgumentException(what + " must be within 1..65535, was " + value);
            }
        }

        /** Configuration that predates local mode. */
        public Database(String host, int port, String username, String password, int limitPerServer,
                        String publicHost, int publicPort) {
            this(host, port, username, password, limitPerServer, publicHost, publicPort, MODE_EXTERNAL, 0);
        }

        /**
         * A host an operator has configured. Exists so callers and tests never depend on the component
         * order of this record, and so the defaults are named in one place.
         */
        public static Database forHost(String host, int port, String username, String password, int limitPerServer,
                                       String publicHost, int publicPort) {
            return new Database(host, port, username, password, limitPerServer, publicHost, publicPort);
        }

        /**
         * The same, with the common defaults: upstream's three databases per server, and a public address
         * derived from the core's own when the panel shows an operator where to connect.
         */
        public static Database forHost(String host, int port, String username, String password) {
            return new Database(host, port, username, password, DEFAULT_LIMIT_PER_SERVER, "", 0);
        }

        /** This core runs its own MariaDB, on MySQL's own port. */
        public static Database forLocal() {
            return forLocal(DEFAULT_LOCAL_PORT);
        }

        /**
         * The same, on a port the operator chose.
         *
         * <p>The published port is left to the constructor, which derives it from the local one, so the
         * address shown to an operator and the port the server actually listens on cannot drift apart.
         */
        public static Database forLocal(int port) {
            return new Database("", DEFAULT_PORT, "", "", DEFAULT_LIMIT_PER_SERVER, "", 0, MODE_LOCAL, port);
        }

        /** True when this core runs the database server itself instead of talking to somebody else's. */
        public boolean isLocal() {
            return MODE_LOCAL.equals(mode);
        }

        /** True once a database server is available - an operator's, or this core's own. */
        public boolean isConfigured() {
            return isLocal() || !host.isEmpty();
        }

        /**
         * The address an operator connects to: the published one, or the core's own public address when
         * none was published.
         */
        public String publicHostOr(String corePublicAddress) {
            if (!publicHost.isEmpty()) {
                return publicHost;
            }
            return corePublicAddress == null ? "" : corePublicAddress.trim();
        }
    }

    /**
     * The account the operator writes into the configuration file.
     *
     * <p>It exists so that a fresh install has a known way in: the password is hashed into the
     * user store on the first boot, and the plaintext never has to live anywhere else. Blanking
     * the password in the configuration afterwards is fine - the account keeps working from the
     * stored hash.
     */
    public record Owner(String username, String password, String email) {

        public static final Owner NONE = new Owner("", "", "");

        public Owner(String username, String password) {
            this(username, password, "");
        }

        public Owner {
            username = username == null ? "" : username.trim();
            password = password == null ? "" : password;
            email = email == null ? "" : email.trim().toLowerCase(java.util.Locale.ROOT);
        }

        /** True when both halves are present, so the owner account can be set up. */
        public boolean isConfigured() {
            return !username.isEmpty() && !password.isEmpty();
        }
    }

    /** Configuration that predates the owner account. */
    public CoreConfig(String listenHost, int listenPort, int primaryPort, int memoryLimitMb,
                      List<Integer> ownedPorts, String panelUrl, String nodeToken) {
        this(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken, Owner.NONE,
                Email.DISABLED, "");
    }

    /** Configuration that predates the email setting. */
    public CoreConfig(String listenHost, int listenPort, int primaryPort, int memoryLimitMb,
                      List<Integer> ownedPorts, String panelUrl, String nodeToken, Owner owner) {
        this(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken, owner,
                Email.DISABLED, "");
    }

    /** Configuration that predates the public address. */
    public CoreConfig(String listenHost, int listenPort, int primaryPort, int memoryLimitMb,
                      List<Integer> ownedPorts, String panelUrl, String nodeToken, Owner owner, Email email) {
        this(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken, owner, email, "");
    }

    /** Configuration that predates the database settings. */
    public CoreConfig(String listenHost, int listenPort, int primaryPort, int memoryLimitMb,
                      List<Integer> ownedPorts, String panelUrl, String nodeToken, Owner owner, Email email,
                      String publicAddress) {
        this(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken, owner, email,
                publicAddress, Database.DISABLED, false, true, 0);
    }

    /** Wings' default daemon port; the panel's node configuration has to agree with it. */
    public static final int DEFAULT_LISTEN_PORT = 8080;

    /** What the host's egg uses when it says nothing. */
    public static final int DEFAULT_PRIMARY_PORT = 25565;

    public static final String CONFIG_FILE_NAME = "hydra-config.json";

    /** What the orchestrator that came before this one called its configuration file. */
    public static final String LEGACY_CONFIG_FILE_NAME = "config.json";

    /** The password a fresh install of the previous core shipped with; never adopted. */
    private static final String LEGACY_DEFAULT_PASSWORD = "admin";

    /** Below this an adopted password is treated as left over, not chosen. */
    private static final int MIN_LEGACY_PASSWORD_LENGTH = 8;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public CoreConfig {
        listenHost = listenHost == null || listenHost.isBlank() ? "0.0.0.0" : listenHost.trim();
        panelUrl = panelUrl == null ? "" : stripTrailingSlash(panelUrl.trim());
        nodeToken = nodeToken == null ? "" : nodeToken.trim();
        ownedPorts = normalisePorts(ownedPorts);
        owner = owner == null ? Owner.NONE : owner;
        email = email == null ? Email.DISABLED : email;
        publicAddress = publicAddress == null ? "" : publicAddress.trim();
        database = database == null ? Database.DISABLED : database;
        if (listenPort < 1 || listenPort > 65535) {
            throw new IllegalArgumentException("listenPort must be within 1..65535, was " + listenPort);
        }
        if (primaryPort < 1 || primaryPort > 65535) {
            throw new IllegalArgumentException("primaryPort must be within 1..65535, was " + primaryPort);
        }
        if (memoryLimitMb < 0) {
            throw new IllegalArgumentException("memoryLimitMb must not be negative, was " + memoryLimitMb);
        }
    }

    private static String stripTrailingSlash(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    private static List<Integer> normalisePorts(List<Integer> ports) {
        if (ports == null || ports.isEmpty()) {
            return List.of();
        }
        TreeSet<Integer> sorted = new TreeSet<>();
        for (Integer port : ports) {
            if (port == null || port < 1 || port > 65535) {
                throw new IllegalArgumentException("not a port: <" + port + ">");
            }
            sorted.add(port);
        }
        return List.copyOf(sorted);
    }

    /**
     * Reads the persisted configuration, then lets the host's environment override the parts
     * the host owns.
     *
     * @throws IOException           when a configuration file exists but cannot be read or parsed
     * @throws IllegalStateException when the host passes a value that is not usable - refusing
     *                               beats silently running on a port nobody allocated
     */
    public static CoreConfig load(Path file, Map<String, String> environment) throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(environment, "environment");

        CoreConfig persisted = readIfPresent(file);
        // A volume that still has the previous core's config.json: its owner account, address and port are
        // taken over when nothing else says otherwise, so replacing the jar does not also mean writing a
        // configuration file by hand before the panel can be opened.
        CoreConfig base = persisted != null ? persisted
                : legacy(file.resolveSibling(LEGACY_CONFIG_FILE_NAME))
                        .orElse(new CoreConfig("0.0.0.0", DEFAULT_LISTEN_PORT, DEFAULT_PRIMARY_PORT, 0, List.of(), "",
                                "", Owner.NONE, Email.DISABLED, ""));

        Integer primaryPort = portFromEnvironment(environment, "SERVER_PORT", "PORT");
        Integer listenPort = portFromEnvironment(environment, "HYDRA_LISTEN_PORT");
        Integer memoryLimit = memoryFromEnvironment(environment);
        List<Integer> ownedPorts = environment.containsKey("HYDRA_OWNED_PORTS")
                ? parsePortList(environment.get("HYDRA_OWNED_PORTS"))
                : null;
        Boolean autoUpdate = booleanFromEnvironment(environment, "HYDRA_AUTO_UPDATE");
        Boolean checkFromEnvironment = booleanFromEnvironment(environment, "HYDRA_UPDATE_CHECK");
        Integer interval = intervalFromEnvironment(environment, "HYDRA_UPDATE_INTERVAL_MINUTES");

        return new CoreConfig(
                base.listenHost(),
                listenPort != null ? listenPort : base.listenPort(),
                primaryPort != null ? primaryPort : base.primaryPort(),
                memoryLimit != null ? memoryLimit : base.memoryLimitMb(),
                ownedPorts != null ? ownedPorts : base.ownedPorts(),
                base.panelUrl(),
                base.nodeToken(),
                base.owner(),
                base.email(),
                base.publicAddress(),
                base.database(),
                autoUpdate != null ? autoUpdate : base.autoUpdate(),
                checkFromEnvironment != null ? checkFromEnvironment : base.updateCheck(),
                interval != null ? interval : base.updateIntervalMinutes());
    }

    /**
     * The previous core's configuration, as far as it can still be used.
     *
     * <p>Only the parts that decide "can the operator get in, and on which address": its owner account,
     * its bind address and its port. The password is taken only if it is a password - the stock default
     * and anything too short to be one are ignored, and a fresh account is minted instead. A migration is
     * not allowed to be the reason a panel keeps a password of "admin".
     */
    private static Optional<CoreConfig> legacy(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            JsonObject parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            String host = text(parsed, "listenHost");
            int port = number(parsed, "listenPort", DEFAULT_LISTEN_PORT);
            Owner owner = usable(text(parsed, "adminUser"), text(parsed, "adminPass"))
                    ? new Owner(text(parsed, "adminUser"), text(parsed, "adminPass"), text(parsed, "adminEmail"))
                    : Owner.NONE;
            return Optional.of(new CoreConfig(host.isBlank() ? "0.0.0.0" : host, port, DEFAULT_PRIMARY_PORT,
                    0, List.of(), "", "", owner, Email.DISABLED, text(parsed, "publicBaseUrl")));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Why the previous core's credentials were not taken over, when they were not.
     *
     * <p>The one thing an operator must not have to guess: their old username and password no longer work,
     * and the console has to say so and point at the account it printed instead. Silence here is a person
     * staring at "these credentials do not match our records" with no way forward.
     *
     * <p>The password itself is never written out: this line is shown on a hosting console that gets
     * screenshotted, and the operator already knows the password they are typing. Only the reason is said.
     */
    public static Optional<String> legacyRejection(Path legacyConfigFile) {
        if (legacyConfigFile == null || !Files.isRegularFile(legacyConfigFile)) {
            return Optional.empty();
        }
        try {
            JsonObject parsed = JsonParser.parseString(Files.readString(legacyConfigFile, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            String user = text(parsed, "adminUser");
            String password = text(parsed, "adminPass");
            if (user.isBlank() || password.isBlank() || usable(user, password)) {
                return Optional.empty();
            }
            String reason = password.equalsIgnoreCase(LEGACY_DEFAULT_PASSWORD)
                    ? "that is the password the previous build shipped with"
                    : "its password is shorter than " + MIN_LEGACY_PASSWORD_LENGTH + " characters";
            return Optional.of("the previous " + LEGACY_CONFIG_FILE_NAME + " signs in as <" + user
                    + ">, and that account was not taken over because " + reason
                    + "; the account to sign in with is the one on the owner line above");
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** True when the previous core's credentials are a real choice rather than a shipped default. */
    private static boolean usable(String user, String password) {
        return user != null && !user.isBlank()
                && password != null
                && password.length() >= MIN_LEGACY_PASSWORD_LENGTH
                && !password.equalsIgnoreCase(LEGACY_DEFAULT_PASSWORD);
    }

    private static String text(JsonObject object, String field) {
        com.google.gson.JsonElement value = object.get(field);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static int number(JsonObject object, String field, int fallback) {
        com.google.gson.JsonElement value = object.get(field);
        if (value == null || value.isJsonNull()) {
            return fallback;
        }
        try {
            int parsed = value.getAsInt();
            return parsed >= 1 && parsed <= 65535 ? parsed : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static CoreConfig readIfPresent(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IOException("could not read " + file + ": " + e.getMessage(), e);
        }
        try {
            CoreConfig parsed = GSON.fromJson(raw, CoreConfig.class);
            parsed = withUpdateDefaultsFrom(raw, parsed);
            if (parsed == null) {
                throw new IOException(file.getFileName() + " is empty");
            }
            return parsed;
        } catch (RuntimeException e) {
            throw new IOException(file.getFileName() + " is not readable as configuration: " + e.getMessage(), e);
        }
    }

    /**
     * The same configuration, with the two update settings a file written before them cannot carry.
     *
     * <p>GSON leaves a missing primitive at its zero value, so a configuration from an older core would read as
     * "no startup check" - the opposite of the default. What the file says decides, not the absence of keys it
     * never heard of.
     */
    static CoreConfig withUpdateDefaultsFrom(String raw, CoreConfig parsed) {
        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            boolean check = json.has("updateCheck") ? parsed.updateCheck() : true;
            int interval = json.has("updateIntervalMinutes") ? parsed.updateIntervalMinutes() : 0;
            if (check == parsed.updateCheck() && interval == parsed.updateIntervalMinutes()) {
                return parsed;
            }
            return parsed.withUpdates(check, interval);
        } catch (RuntimeException e) {
            return parsed;
        }
    }

    /** Persists the configuration atomically; a half-written config would lose the node token. */
    public void save(Path file) throws IOException {
        AtomicFile.write(file, GSON.toJson(this));
    }

    /** The same configuration with automatic updating set the way an operator just asked for; the caller saves it. */
    public CoreConfig withAutoUpdate(boolean on) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken,
                owner, email, publicAddress, database, on, updateCheck, updateIntervalMinutes);
    }

    /** The same configuration with the startup check and the background interval set; the caller saves it. */
    public CoreConfig withUpdates(boolean check, int intervalMinutes) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken,
                owner, email, publicAddress, database, autoUpdate, check, Math.max(0, intervalMinutes));
    }

    /**
     * Whether the one check at startup happens.
     *
     * <p>On by default: a core that never says whether it is current is a core nobody can keep current. Off is for
     * an operator who would rather ask by hand.
     */
    public static boolean updateCheckIn(Path file, Map<String, String> environment) {
        Boolean fromEnvironment = booleanFromEnvironment(environment, "HYDRA_UPDATE_CHECK");
        if (fromEnvironment != null) {
            return fromEnvironment;
        }
        try {
            CoreConfig persisted = readIfPresent(file);
            return persisted == null || persisted.updateCheck();
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /** Minutes between background update checks, 0 meaning never. Off by default. */
    public static int updateIntervalIn(Path file, Map<String, String> environment) {
        Integer fromEnvironment = intervalFromEnvironment(environment, "HYDRA_UPDATE_INTERVAL_MINUTES");
        if (fromEnvironment != null) {
            return fromEnvironment;
        }
        try {
            CoreConfig persisted = readIfPresent(file);
            return persisted == null ? 0 : persisted.updateIntervalMinutes();
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /**
     * Whether automatic updating is on right now: the host's environment first, then the file, and off when there
     * is nothing to read.
     *
     * <p>Read rather than remembered, because an operator can turn it on from the console of a running core and
     * because the panel has to answer about what the next start will read.
     */
    public static boolean autoUpdateIn(Path file, Map<String, String> environment) {
        Boolean fromEnvironment = booleanFromEnvironment(environment, "HYDRA_AUTO_UPDATE");
        if (fromEnvironment != null) {
            return fromEnvironment;
        }
        try {
            CoreConfig persisted = readIfPresent(file);
            return persisted != null && persisted.autoUpdate();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** True once the panel has told us where it is and what to authenticate with. */
    public boolean hasNodeCredentials() {
        return !panelUrl.isEmpty() && !nodeToken.isEmpty();
    }

    public CoreConfig withNodeCredentials(String url, String token) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, url, token, owner, email,
                publicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    public CoreConfig withOwnedPorts(List<Integer> ports) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ports, panelUrl, nodeToken, owner, email,
                publicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    public CoreConfig withMemoryLimitMb(int memory) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memory, ownedPorts, panelUrl, nodeToken, owner, email,
                publicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    public CoreConfig withListenPort(int port) {
        return new CoreConfig(listenHost, port, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken, owner, email,
                publicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    public CoreConfig withOwner(Owner newOwner) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken,
                newOwner, email, publicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    public CoreConfig withEmail(Email newEmail) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken,
                owner, newEmail, publicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    /** Pins the address the panel is announced on, instead of having it detected at boot. */
    public CoreConfig withPublicAddress(String newPublicAddress) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken,
                owner, email, newPublicAddress, database, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    /** Points this core at a MySQL/MariaDB server, or turns database provisioning off with {@link Database#DISABLED}. */
    public CoreConfig withDatabase(Database newDatabase) {
        return new CoreConfig(listenHost, listenPort, primaryPort, memoryLimitMb, ownedPorts, panelUrl, nodeToken,
                owner, email, publicAddress, newDatabase, autoUpdate, updateCheck, updateIntervalMinutes);
    }

    private static Integer portFromEnvironment(Map<String, String> environment, String... keys) {
        for (String key : keys) {
            String raw = environment.get(key);
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            try {
                int port = Integer.parseInt(trimmed);
                if (port < 1 || port > 65535) {
                    throw new NumberFormatException("outside 1..65535");
                }
                return port;
            } catch (NumberFormatException e) {
                throw new IllegalStateException(
                        "the host set " + key + "=<" + raw + ">, which is not a port; refusing to guess", e);
            }
        }
        return null;
    }

    private static Integer memoryFromEnvironment(Map<String, String> environment) {
        String raw = environment.get("SERVER_MEMORY");
        if (raw == null) {
            return null;
        }
        try {
            int memory = Integer.parseInt(raw.trim());
            if (memory < 0) {
                throw new NumberFormatException("negative");
            }
            return memory;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "the host set SERVER_MEMORY=<" + raw + ">, which is not a memory limit", e);
        }
    }

    /**
     * A yes or no the host can set, and nothing else: absent means the configuration file decides.
     *
     * <p>Written for the egg's own environment, where an operator turns automatic updating on in the hosting
     * panel's startup variables rather than by editing a file inside the volume.
     */
    private static Boolean booleanFromEnvironment(Map<String, String> environment, String name) {
        String raw = environment.get(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            case "1", "true", "yes", "on" -> Boolean.TRUE;
            case "0", "false", "no", "off" -> Boolean.FALSE;
            default -> throw new IllegalStateException("the host set " + name + "=<" + raw + ">, which is not a"
                    + " yes or a no");
        };
    }

    /** Minutes between background update checks, when the host sets one. */
    private static Integer intervalFromEnvironment(Map<String, String> environment, String name) {
        String raw = environment.get(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int minutes = Integer.parseInt(raw.trim());
            return minutes < 0 ? 0 : minutes;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("the host set " + name + " to a value that is not a number of"
                    + " minutes: " + raw, e);
        }
    }

    private static List<Integer> parsePortList(String raw) {
        List<Integer> ports = new ArrayList<>();
        for (String piece : raw.split(",")) {
            String trimmed = piece.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                int port = Integer.parseInt(trimmed);
                if (port < 1 || port > 65535) {
                    throw new NumberFormatException("outside 1..65535");
                }
                ports.add(port);
            } catch (NumberFormatException e) {
                throw new IllegalStateException(
                        "HYDRA_OWNED_PORTS contains <" + piece + ">, which is not a port", e);
            }
        }
        return ports;
    }
}