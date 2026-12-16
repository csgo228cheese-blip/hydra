package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * A MariaDB the core brings up itself, inside its own volume.
 *
 * <p>Upstream Pterodactyl hands a server a database on a MySQL host the operator runs somewhere else,
 * and that is what this core did too - until an installation had no such host. Local mode is the
 * second implementation of {@link MySqlAdmin}'s seam: the databases, the statements, the panel and
 * every permission are unchanged, and only the thing underneath the JDBC connection differs.
 *
 * <p>What it costs is stated rather than hidden, because the operator did not ask for a daemon: the
 * download is about 343 MB, the unpacked installation about 1.1 GB, and the running server idles
 * around 87 MB of resident memory. The download and unpacking start in the background as soon as a core
 * is configured for it (see {@link #prepareAsync()}), because minutes of it do not belong on a request the
 * browser will abandon; the server itself - the 87 MB - is created and started only by the first database
 * that actually needs it, and stopped again when the core closes.
 *
 * <p>It is x86_64 only, and refuses anything else with the reason: MariaDB publishes its Linux
 * {@code bintar} for x86_64 alone, while Oracle publishes an aarch64 MySQL - a difference in what the
 * vendors ship, not something this core can work around.
 *
 * <p>The administrator this core uses is a dedicated {@code hydra} account whose password is generated
 * once, sealed with the panel's {@link SecretBox}, and written into the {@code database} section of the
 * configuration; {@code root} is left as {@code mariadb-install-db} made it (a password the server
 * only accepts over its own loopback, which is the recovery path if the panel's key is ever replaced).
 * The password is never logged, and the JDBC connection that reaches the panel carries the unsealed
 * value only in memory.
 */
public final class LocalMariaDb {

    /** The LTS release this core provisions. archive.mariadb.org keeps every release, so this is stable. */
    public static final String RELEASE = "11.4.14";

    /** The account the core administers this server with. The panel's plugin accounts are separate. */
    public static final String ADMIN_USERNAME = "hydra";

    /** The variant of the bintar to take: the one linked against the systemd the base image already has. */
    private static final String ARCHIVE_VARIANT = "bintar-linux-systemd-x86_64";

    private static final String ARCHIVE_BASE =
            "https://archive.mariadb.org/mariadb-" + RELEASE + "/" + ARCHIVE_VARIANT;

    /**
     * The buffer pool is turned down from MariaDB's own 128 MB. This database shares one container's
     * memory with every Minecraft server in it, and none of them is running a busy website: the pool that
     * makes a magnitude of difference is the game's, not this one's.
     */
    private static final String BUFFER_POOL_SIZE = "64M";

    private static final Duration INSTALL_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration START_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** How the checksum list is reached. Injected so tests never touch the network. */
    public interface Fetcher {
        String get(String url) throws IOException, InterruptedException;
    }

    /**
     * Everything in local mode that touches a MariaDB installation: a download, a child process, a
     * connection. Injected so the lifecycle - fetch once, start once, keep one connection - can be proven
     * without 343 MB and a server.
     */
    public interface Engine {
        /** True when the server is answering right now. It never starts one. */
        boolean isRunning();

        /**
         * Downloads, verifies and unpacks the installation if it is not already here, and does nothing
         * else - no data directory, no process. This is the slow part (minutes, and 343 MB), and it is
         * separated so it can be done off a request path and never while the core is closing.
         */
        void download(java.util.function.LongConsumer progress) throws IOException;

        /** True when the installation is already unpacked and usable, without starting anything. */
        boolean isInstalled();

        /** Creates the data directory and its system tables if they are not already there. */
        void initialise() throws IOException;

        /** Starts the server and returns once it accepts connections. */
        void start() throws IOException;

        /** Runs statements as the installation's own {@code root} account, before the core has one. */
        void executeAsRoot(List<String> statements) throws IOException;

        /** Opens the administrator connection the panel keeps, with a plaintext, in-memory password. */
        Connection connect(String username, String password) throws IOException;

        /** Stops the server cleanly; a no-op when it is not running. */
        void stop();
    }

    private final Path volumeRoot;
    private final CoreConfig.Database database;
    private final SecretBox secrets;
    private final Path configFile;
    private final Engine engine;
    private final Object lock = new Object();

    /** Set the first time the server is actually needed, so construction never has a side effect. */
    private boolean broughtUp;

    /** The one connection the panel reuses, and null until it is asked for. */
    private MySqlAdmin connection;

    /** When a database operation last needed this server, so that an idle one can be stopped. */
    private volatile long lastUsedAt = System.currentTimeMillis();

    /** The thread that stops it again when nothing needs it, or null when nobody asked for that. */
    private volatile Thread idleWatcher;

    /** The unsealed administrator password, generated once and never written anywhere but the config. */
    private String administratorPassword;

    /**
     * @param volumeRoot the volume every state file lives in; the installation goes to
     *                   {@code runtime/db/} under it
     * @param database   the configuration section, which must be in {@link CoreConfig.Database#MODE_LOCAL}
     * @param secrets    the panel's sealing key, used to read and write the administrator password
     */
    public LocalMariaDb(Path volumeRoot, CoreConfig.Database database, SecretBox secrets, Fetcher fetcher) {
        this(volumeRoot, database, secrets, fetcher, null);
    }

    /** The same, with the thing that touches MariaDB supplied by a test. */
    LocalMariaDb(Path volumeRoot, CoreConfig.Database database, SecretBox secrets, Fetcher fetcher, Engine engine) {
        this.volumeRoot = Objects.requireNonNull(volumeRoot, "volumeRoot").toAbsolutePath().normalize();
        this.database = Objects.requireNonNull(database, "database");
        if (!database.isLocal()) {
            throw new IllegalArgumentException("local mode is the only thing this class runs, and the"
                    + " configured mode is " + database.mode());
        }
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.configFile = this.volumeRoot.resolve(CoreConfig.CONFIG_FILE_NAME);
        this.engine = engine != null ? engine : new MariaDb(Objects.requireNonNull(fetcher, "fetcher"), this);
    }

    /** Production wiring: the real installation, downloaded from archive.mariadb.org. */
    public static LocalMariaDb overHttp(Path volumeRoot, CoreConfig.Database database, SecretBox secrets) {
        HttpClient client = HttpClients.shared();
        Fetcher fetcher = url -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "hydra-core")
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("archive.mariadb.org answered " + response.statusCode() + " for " + url);
            }
            return response.body();
        };
        return new LocalMariaDb(volumeRoot, database, secrets, fetcher);
    }

    /** Where the unpacked installation lives: {@code runtime/db/<release>/}. */
    public Path directory() {
        return volumeRoot.resolve("runtime").resolve("db").resolve(RELEASE);
    }

    /** Where the MySQL data directory lives, and the one thing that survives a core restart. */
    public Path dataDirectory() {
        return volumeRoot.resolve("runtime").resolve("db").resolve("data");
    }

    /** The Unix socket the server listens on; also how {@code mariadb-admin} reaches it. */
    public Path socketFile() {
        return volumeRoot.resolve("runtime").resolve("db").resolve("mariadb.sock");
    }

    /** The pid file the server writes, which is how a successor core finds it. */
    public Path pidFile() {
        return volumeRoot.resolve("runtime").resolve("db").resolve("mariadb.pid");
    }

    /** Where the server's own log goes, and where an early startup failure lands. */
    public Path logFile() {
        return volumeRoot.resolve("runtime").resolve("db").resolve("mariadb.log");
    }

    /** The port the server listens on, from the configuration. */
    public int port() {
        return database.localPort();
    }

    /**
     * True when the server is up right now.
     *
     * <p>For a screen that only shows the state: it never provisions, downloads or starts anything, so
     * opening the administration page cannot cost 343 MB.
     */
    public boolean isRunning() {
        return engine.isRunning();
    }

    /** What the installation of the local engine is doing right now. */
    public enum State {
        /** Nothing has asked for it yet. */
        IDLE,
        /** The archive is being fetched and unpacked, once, in the background. */
        FETCHING,
        /** It is unpacked and usable; the server starts when the first database needs it. */
        READY,
        /** The fetch failed, and {@link #preparationError()} says why. */
        FAILED
    }

    /** The size of the archive an operator is told to expect, so that a progress bar has something to fill. */
    public static final long EXPECTED_ARCHIVE_BYTES = 343L * 1024 * 1024;

    private volatile State state = State.IDLE;
    private volatile long receivedBytes;
    private volatile long totalBytes = EXPECTED_ARCHIVE_BYTES;
    private volatile String preparationError = "";

    public State state() {
        return state;
    }

    /** How much of the archive has arrived, for the bar an operator watches. */
    public long receivedBytes() {
        return receivedBytes;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public String preparationError() {
        return preparationError;
    }

    /** Whether the installation is unpacked and usable, without starting anything. */
    public boolean isReady() {
        return state == State.READY || engine.isInstalled();
    }

    /**
     * Prepares the installation in the background and answers the state right now.
     *
     * <p>This is what an operator asks for when they create their first database on a local engine: the archive
     * takes minutes, so it happens off the request and the panel watches {@link #receivedBytes()} grow. A second
     * caller, and the hundredth database, joins the preparation already running, so an engine is fetched once and
     * never once per database.
     */
    public synchronized State prepareAsync() {
        if (isReady()) {
            state = State.READY;
            return state;
        }
        if (state == State.FETCHING) {
            return state;
        }
        state = State.FETCHING;
        receivedBytes = 0;
        totalBytes = EXPECTED_ARCHIVE_BYTES;
        preparationError = "";
        Thread worker = new Thread(() -> {
            try {
                System.out.println("[hydra] fetching the local database engine; this happens once");
                engine.download(bytes -> receivedBytes = bytes);
                receivedBytes = totalBytes;
                state = State.READY;
                System.out.println("[hydra] the local database engine is ready; its server starts with the first"
                        + " database that needs it");
            } catch (IOException | RuntimeException e) {
                state = State.FAILED;
                preparationError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                System.out.println("[hydra] the local database engine could not be fetched: " + preparationError);
            }
        }, "hydra-database-fetch");
        worker.setDaemon(true);
        worker.start();
        return state;
    }

    /**
     * Makes the server usable, once: downloads and unpackages it if needed, initialises it if needed,
     * starts it if it is not running, and prepares the administrator account.
     *
     * <p>Called at most a handful of times for the lifetime of a core. Two requests that arrive together
     * must not each fetch and start a server, which is what the lock and {@link #broughtUp} are for; a
     * server that has died since is started again, because a crash is not a reason for the panel to stay
     * broken.
     *
     * @throws IOException when this host cannot run it, the download fails its checksum, or it does not
     *                     come up - with the reason, because an operator has to be able to act on it
     */
    public void bringUp() throws IOException {
        ensureUp();
    }


    /**
     * The administrator connection the panel's database work runs on.
     *
     * <p>One connection is kept and reused, because the panel asks several times while answering one
     * request and MySQL is not made faster by being asked to authenticate four times. A connection the
     * server has dropped - a crash and a restart - is thrown away and opened again, so the request after
     * the restart works rather than answering "the MySQL host refused" for ever.
     */
    public MySqlAdmin admin() throws IOException {
        ensureUp();
        synchronized (lock) {
            if (connection != null) {
                try {
                    connection.ping();
                    return connection;
                } catch (IOException gone) {
                    connection.close();
                    connection = null;
                }
            }
            connection = MySqlAdmin.over(engine.connect(ADMIN_USERNAME, administratorPassword));
            return connection;
        }
    }

    /** Closes the connection and stops the server, if this core is the one that started it. */
    public void close() {
        stop();
    }

    /**
     * Stops the server now, keeping its data: whatever needs it next starts it again.
     *
     * <p>Only the connection this core owns is closed; the server's own shutdown is the engine's ({@code
     * mysqladmin shutdown} on the local mode), which leaves every database intact on disk.
     */
    public void stop() {
        synchronized (lock) {
            MySqlAdmin held = connection;
            connection = null;
            try {
                if (held != null) {
                    held.close();
                }
            } finally {
                engine.stop();
                broughtUp = false;
            }
        }
    }

    /**
     * Stops the server when nothing has needed it for a while, and lets whatever needs it next start it again.
     *
     * <p>A local database started once and left running is a daemon of its own: tens of megabytes and a resident
     * working set, for a panel whose servers are all stopped. The caller says what "in use" means, because this
     * class cannot know whether a running server has databases; the grace is the caller's too. Everything that
     * talks to this server goes through {@link #admin()}, which starts it, so stopping it costs one slow first
     * query rather than a broken panel.
     */
    public void watchIdle(Duration grace, java.util.function.BooleanSupplier inUse) {
        Thread watchdog = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(Math.max(1000L, grace.toMillis() / 4));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!isRunning()) {
                    continue;
                }
                if (inUse.getAsBoolean()) {
                    lastUsedAt = System.currentTimeMillis();
                    continue;
                }
                if (System.currentTimeMillis() - lastUsedAt < grace.toMillis()) {
                    continue;
                }
                stop();
                System.out.println("[hydra] the local database was stopped: nothing has used it for "
                        + grace.toMinutes() + " minutes and no running server has databases. It starts again as"
                        + " soon as one needs it");
            }
        }, "hydra-database-idle");
        watchdog.setDaemon(true);
        idleWatcher = watchdog;
        watchdog.start();
    }

    /** When a database operation last needed this server. */
    public long lastUsedAt() {
        return lastUsedAt;
    }

    /**
     * The whole preparation, with the download deliberately outside the lifecycle lock.
     *
     * <p>The lock is what makes "start once" true, and a download can hold a thread for minutes. Closing
     * the core must never have to wait for a download it is about to abandon, so the slow step runs before
     * the lock is taken; the engine makes it single-flight, so two callers still download once.
     */
    private void ensureUp() throws IOException {
        lastUsedAt = System.currentTimeMillis();
        synchronized (lock) {
            if (broughtUp && engine.isRunning()) {
                return;
            }
        }
        engine.download(bytes -> { });
        synchronized (lock) {
            bringUpLocked();
        }
    }

    private void bringUpLocked() throws IOException {
        boolean up = engine.isRunning();
        if (broughtUp && up) {
            return;
        }
        if (up) {
            // A previous core started this server and the container outlived it - a hot update, or a core
            // that was killed. It is ours to use and ours to stop; starting a second one would only fight
            // this one for the port.
            System.out.println("[hydra] adopting the local database server that is already running");
        } else {
            if (broughtUp) {
                // It was up and is not any more: say so rather than restart it in silence, because an
                // operator whose databases stopped working for a minute deserves the reason.
                System.out.println("[hydra] the local database server had stopped; starting it again");
            }
            engine.initialise();
            engine.start();
        }
        String password = administratorPassword();
        engine.executeAsRoot(administratorStatements(ADMIN_USERNAME, password));
        if (connection != null) {
            // It was talking to a process that is no longer the one answering.
            connection.close();
            connection = null;
        }
        broughtUp = true;
    }

    /**
     * The administrator password, generated the first time it is needed and sealed afterwards.
     *
     * <p>It has to be readable again - the account exists on the server - so it cannot be hashed, and a
     * plaintext password in a configuration file is a credential in every backup of that file. It is
     * sealed with the panel's key instead, exactly like the two-factor secrets and the per-database
     * passwords. A value that key cannot open (the key file was replaced, or somebody edited the field)
     * is treated as ours-but-unreadable: the server's own root account can always reset the
     * administrator, and refusing here would mean a database server nobody can administer again.
     */
    private String administratorPassword() throws IOException {
        if (administratorPassword != null) {
            return administratorPassword;
        }
        String sealedValue = database.password();
        if (!sealedValue.isBlank()) {
            try {
                administratorPassword = secrets.open(sealedValue);
                return administratorPassword;
            } catch (IllegalArgumentException notThisKey) {
                System.out.println("[hydra] the sealed local database password cannot be read with this panel's"
                        + " key; the administrator account is given a new one");
            }
        }
        administratorPassword = MySqlAdmin.newAccountPassword();
        persistSealedPassword(secrets.seal(administratorPassword));
        return administratorPassword;
    }

    /**
     * Records the sealed password in the configuration file's {@code database} section.
     *
     * <p>The file is read and one field is replaced rather than being rewritten from this core's own
     * in-memory copy: the operator's comments are JSON and would not survive either way, but a setting
     * they changed in the file while the core was running must not be reverted by recording a password.
     */
    private void persistSealedPassword(String sealedValue) throws IOException {
        JsonObject root = new JsonObject();
        if (Files.isRegularFile(configFile)) {
            try {
                JsonElement parsed = JsonParser.parseString(Files.readString(configFile, StandardCharsets.UTF_8));
                if (!parsed.isJsonObject()) {
                    throw new IllegalStateException("the top level is not a JSON object");
                }
                root = parsed.getAsJsonObject();
            } catch (RuntimeException e) {
                throw new IOException("could not read " + CoreConfig.CONFIG_FILE_NAME
                        + " to record the local database password: " + e.getMessage(), e);
            }
        }
        JsonObject section = root.has("database") && root.get("database").isJsonObject()
                ? root.getAsJsonObject("database")
                : new JsonObject();
        section.addProperty("password", sealedValue);
        root.add("database", section);
        AtomicFile.write(configFile, GSON.toJson(root));
    }

    // ---------------------------------------------------------------- testable shapes

    /** The name of the bintar, which is also the name the checksum list names it by. */
    public static String archiveFileName() {
        return "mariadb-" + RELEASE + "-linux-systemd-x86_64.tar.gz";
    }

    /** The archive itself, next to the one published checksum. */
    public static String archiveUrl() {
        return ARCHIVE_BASE + "/" + archiveFileName();
    }

    /** The list that carries the SHA-256 for every file in the same directory. */
    public static String checksumsUrl() {
        return ARCHIVE_BASE + "/sha256sums.txt";
    }

    /**
     * The digest {@code sha256sums.txt} publishes for one file, or empty when it names none.
     *
     * <p>The format is {@code sha256sum}'s own: a 64-digit digest, two spaces, and the file name - which
     * GNU's tool prefixes with {@code *} for a binary-mode entry. A file the list does not name is a file
     * this core will not run: the whole point of the list is that the bytes were verified.
     */
    public static Optional<String> checksumIn(String sha256sumsText, String fileName) {
        if (sha256sumsText == null || sha256sumsText.isBlank()) {
            return Optional.empty();
        }
        for (String line : sha256sumsText.split("\n")) {
            String trimmed = line.strip();
            int gap = trimmed.indexOf(' ');
            if (gap <= 0) {
                continue;
            }
            String digest = trimmed.substring(0, gap).strip();
            String named = trimmed.substring(gap).strip();
            if (named.startsWith("*")) {
                named = named.substring(1);
            }
            if (named.equals(fileName) && digest.matches("[0-9a-fA-F]{64}")) {
                return Optional.of(digest.toLowerCase(Locale.ROOT));
            }
        }
        return Optional.empty();
    }

    /** Why this host cannot run a local MariaDB, or empty when it can. */
    public static Optional<String> platformRefusal() {
        return refusalFor(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    /**
     * The same, against a stated host, so the refusal can be checked without changing this JVM's own
     * properties. MariaDB's Linux {@code bintar} is built for x86_64 and nothing else; a core that
     * downloaded it on aarch64 would install a server that cannot execute, which is worse than saying so.
     */
    static Optional<String> refusalFor(String osName, String architecture) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = architecture == null ? "" : architecture.toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) {
            return Optional.of("local database mode runs a Linux MariaDB, and this host reports <" + osName
                    + ">; point the core at a MySQL host instead, or run it on Linux");
        }
        if (!arch.equals("amd64") && !arch.equals("x86_64")) {
            return Optional.of("MariaDB publishes its Linux bintar for x86_64 only, and this host is <"
                    + architecture + ">, so there is nothing to download that would run here; point the core"
                    + " at a MySQL host instead");
        }
        return Optional.empty();
    }

    /**
     * The statements that make the core's administrator account, in order.
     *
     * <p>{@code ALTER USER} follows {@code CREATE USER IF NOT EXISTS} so that a data directory which was
     * re-initialised, or a password the sealed field no longer describes, comes back to the one value this
     * core holds. The privileges are the whole of {@code *.*} with grant option because the panel then
     * creates databases, users and grants of its own, which is what an administrator of this server is.
     */
    static List<String> administratorStatements(String username, String password) {
        String who = MySqlAdmin.quoteIdentifier(username) + "@" + MySqlAdmin.quoteIdentifier("localhost");
        String secret = MySqlAdmin.quoteLiteral(password);
        return List.of(
                "CREATE USER IF NOT EXISTS " + who + " IDENTIFIED BY " + secret,
                "ALTER USER " + who + " IDENTIFIED BY " + secret,
                "GRANT ALL PRIVILEGES ON *.* TO " + who + " WITH GRANT OPTION",
                "FLUSH PRIVILEGES");
    }

    // ---------------------------------------------------------------- the installation

    /**
     * The real thing: mariadb-install-db, mariadbd as a child process, and JDBC to talk to it.
     *
     * <p>{@code --no-defaults} comes first so no {@code my.cnf} anywhere on the host can change what this
     * server is: a stock database the operator never configured must behave the same on every machine.
     * TLS is off ({@code --skip-ssl}) on purpose - the clients are the game servers in this same
     * container, MariaDB's automatic certificates need an openssl it may not have, and a self-signed
     * certificate a Minecraft plugin cannot verify is a failure mode, not a protection. The port is bound
     * to {@code 0.0.0.0} so a plugin reaches it exactly as it reaches any other database host.
     */
    private static final class MariaDb implements Engine {

        private final Fetcher fetcher;
        private final Path volumeRoot;
        private final int port;
        private final Path directory;
        private final Path dataDirectory;
        private final Path socket;
        private final Path pidFile;
        private final Path logFile;
        private volatile Process process;

        MariaDb(Fetcher fetcher, LocalMariaDb owner) {
            this.fetcher = fetcher;
            this.volumeRoot = owner.volumeRoot;
            this.port = owner.port();
            this.directory = owner.directory();
            this.dataDirectory = owner.dataDirectory();
            this.socket = owner.socketFile();
            this.pidFile = owner.pidFile();
            this.logFile = owner.logFile();
        }

        @Override
        public boolean isRunning() {
            return livePid().isPresent();
        }

        /**
         * The slow half, and the only method here that is safe to call from a background thread: it is
         * single-flight, so a boot-time warm-up and a caller that arrives at the same moment still fetch
         * and unpack once. It never touches the data directory or the process.
         */
        @Override
        public boolean isInstalled() {
            Path basedir = installationRoot();
            return basedir != null && isInstallation(basedir);
        }

        @Override
        public synchronized void download(java.util.function.LongConsumer progress) throws IOException {
            // Checked here rather than in LocalMariaDb's lifecycle, because this is the step that would
            // download and unpack half a gigabyte that cannot execute on this host.
            Optional<String> refusal = platformRefusal();
            if (refusal.isPresent()) {
                throw new IOException(refusal.get());
            }
            Path basedir = installationRoot();
            if (basedir != null && isInstallation(basedir)) {
                return;
            }
            extract(progress);
            if (installationRoot() == null) {
                throw new IOException("the MariaDB archive contained no bin/mariadbd");
            }
        }

        @Override
        public void initialise() throws IOException {
            Path basedir = installationRoot();
            if (basedir == null) {
                throw new IOException("the local MariaDB has not been downloaded yet");
            }
            createDataDirectory(basedir);
        }

        @Override
        public void start() throws IOException {
            Path basedir = installationRoot();
            if (basedir == null) {
                throw new IOException("the local MariaDB has not been downloaded yet");
            }
            deleteQuietly(pidFile);
            List<String> command = new ArrayList<>();
            command.add(tool(basedir, "mariadbd").toString());
            command.add("--no-defaults");
            command.add("--basedir=" + basedir);
            command.add("--datadir=" + dataDirectory);
            command.add("--socket=" + socket);
            command.add("--pid-file=" + pidFile);
            command.add("--port=" + port);
            command.add("--bind-address=0.0.0.0");
            command.add("--log-error=" + logFile);
            // MariaDB refuses to run as the superuser unless it is told that is deliberate. Inside a
            // Pterodactyl container the core is not root and this is never added; it is here because the
            // only place this can run during development is a test run as root.
            if ("root".equals(System.getProperty("user.name"))) {
                command.add("--user=root");
            }
            command.add("--skip-ssl");
            command.add("--innodb_buffer_pool_size=" + BUFFER_POOL_SIZE);
            command.add("--performance_schema=OFF");
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(volumeRoot.toFile())
                    .redirectErrorStream(true)
                    // mariadbd writes its own log through --log-error; this catches the messages it prints
                    // before that file is open, which is where "cannot start" is explained.
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            process = builder.start();
            waitUntilAccepting();
        }

        @Override
        public void executeAsRoot(List<String> statements) throws IOException {
            try (Connection connection = rootConnection(); Statement statement = connection.createStatement()) {
                for (String sql : statements) {
                    statement.execute(sql);
                }
            } catch (SQLException e) {
                throw new IOException("could not prepare the local database administrator: " + e.getMessage(), e);
            }
        }

        @Override
        public Connection connect(String username, String password) throws IOException {
            try {
                return DriverManager.getConnection(connectionUrl("10000"), username, password);
            } catch (SQLException e) {
                throw new IOException("could not connect to the local MariaDB as " + username + ": "
                        + e.getMessage(), e);
            }
        }

        @Override
        public void stop() {
            Optional<Long> pid = livePid();
            process = null;
            if (pid.isEmpty()) {
                deleteQuietly(pidFile);
                return;
            }
            shutdownCleanly();
            waitForExit(pid.get(), SHUTDOWN_TIMEOUT);
            ProcessHandle.of(pid.get()).filter(ProcessHandle::isAlive).ifPresent(handle -> {
                handle.destroy();
                waitForExit(pid.get(), Duration.ofSeconds(10));
                if (handle.isAlive()) {
                    handle.destroyForcibly();
                }
            });
            deleteQuietly(pidFile);
        }

        private void extract(java.util.function.LongConsumer progress) throws IOException {
            String checksum;
            try {
                checksum = checksumIn(fetcher.get(checksumsUrl()), archiveFileName())
                        .orElseThrow(() -> new IOException("archive.mariadb.org publishes no SHA-256 for "
                                + archiveFileName() + "; refusing to install a database server it did not"
                                + " prove"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while asking archive.mariadb.org for the checksum of "
                        + archiveFileName(), e);
            }
            Path parent = directory.getParent();
            Files.createDirectories(parent);
            Software software = new Software("mariadb", "MariaDB", RELEASE, ARCHIVE_VARIANT, archiveFileName(),
                    archiveUrl(), checksum, Software.Checksum.SHA256, 0L, 0, List.of(), false);
            Path archive = parent.resolve(archiveFileName());
            try {
                // Reported every fifty megabytes rather than every five: this runs in the background of a
                // live core, and sixty-nine lines about one download is noise in the host's console.
                java.util.concurrent.atomic.AtomicLong reported = new java.util.concurrent.atomic.AtomicLong();
                new Downloader().download(software, parent, bytes -> {
                    long step = bytes / (50L * 1024 * 1024);
                    if (reported.getAndSet(step) != step) {
                        System.out.println("[hydra] local database: " + (bytes / (1024 * 1024)) + " MB of "
                                + archiveFileName() + " downloaded");
                    }
                });
                TarGz.extract(archive, directory);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while downloading " + archiveFileName(), e);
            } catch (IOException e) {
                // Half an installation is worse than none: the next request must download it again rather
                // than find a directory that looks like a server and cannot start.
                deleteQuietly(directory);
                throw e;
            } finally {
                deleteQuietly(archive);
            }
        }

        private void createDataDirectory(Path basedir) throws IOException {
            if (Files.isDirectory(dataDirectory.resolve("mysql"))) {
                return;
            }
            Files.createDirectories(dataDirectory);
            List<String> command = List.of(
                    tool(basedir, "mariadb-install-db").toString(),
                    "--no-defaults",
                    "--basedir=" + basedir,
                    "--datadir=" + dataDirectory,
                    // root gets a normal, empty password instead of the unix_socket plugin, so that the
                    // account can be reset over the loopback this core connects through.
                    "--auth-root-authentication-method=normal",
                    "--skip-test-db");
            int code = ProcessRunner.run(command, volumeRoot, INSTALL_TIMEOUT,
                    line -> System.out.println("[hydra] mariadb-install-db: " + line));
            if (code != 0) {
                deleteQuietly(dataDirectory);
                throw new IOException("mariadb-install-db failed with exit code " + code
                        + "; the data directory was removed so the next attempt starts clean");
            }
        }

        private void waitUntilAccepting() throws IOException {
            long deadline = System.nanoTime() + START_TIMEOUT.toNanos();
            String last = "it never answered";
            while (System.nanoTime() < deadline) {
                Process started = process;
                if (started != null && !started.isAlive()) {
                    throw new IOException("the local MariaDB exited while starting (code " + started.exitValue()
                            + "): " + tail(logFile));
                }
                try (Connection probe = rootConnection()) {
                    if (probe.isValid(2)) {
                        return;
                    }
                } catch (SQLException e) {
                    last = e.getMessage();
                }
                sleep(250);
            }
            stop();
            throw new IOException("the local MariaDB did not answer within " + START_TIMEOUT.toSeconds()
                    + "s (" + last + "): " + tail(logFile));
        }

        private void shutdownCleanly() {
            Path basedir = installationRoot();
            if (basedir == null) {
                return;
            }
            try {
                List<String> command = List.of(tool(basedir, "mariadb-admin").toString(), "--no-defaults",
                        // The server runs with --skip-ssl, and these clients insist on TLS unless told not to.
                        "--skip-ssl", "--socket=" + socket, "--user=root", "shutdown");
                int code = ProcessRunner.run(command, volumeRoot, SHUTDOWN_TIMEOUT, null);
                if (code != 0) {
                    System.out.println("[hydra] mariadb-admin shutdown answered " + code
                            + "; stopping the local database server directly");
                }
            } catch (IOException e) {
                System.out.println("[hydra] could not shut the local database server down cleanly: "
                        + e.getMessage());
            }
        }

        /** Our child, or the one a previous core left behind, or empty when there is none. */
        private Optional<Long> livePid() {
            Process mine = process;
            if (mine != null && mine.isAlive()) {
                return Optional.of(mine.pid());
            }
            return adoptedPid();
        }

        /**
         * The pid a successor core finds in the pid file.
         *
         * <p>A core update replaces the core but not the container, so this server can outlive the process
         * that started it. The file names it; the command line is checked to be one whose data directory is
         * this one, because a pid belongs to somebody else the moment the number is reused.
         */
        private Optional<Long> adoptedPid() {
            if (!Files.isRegularFile(pidFile)) {
                return Optional.empty();
            }
            long pid;
            try {
                String raw = Files.readString(pidFile, StandardCharsets.UTF_8).strip();
                pid = Long.parseLong(raw);
            } catch (IOException | NumberFormatException e) {
                return Optional.empty();
            }
            return ProcessHandle.of(pid)
                    .filter(ProcessHandle::isAlive)
                    .filter(handle -> handle.info().commandLine()
                            .map(line -> line.contains(dataDirectory.toString()))
                            .orElse(false))
                    .map(ProcessHandle::pid);
        }

        private Connection rootConnection() throws SQLException {
            return DriverManager.getConnection(connectionUrl("5000"), "root", "");
        }

        private String connectionUrl(String connectTimeoutMillis) {
            // sslMode=disable matches the --skip-ssl the server is started with; without it a driver whose
            // default ever changed would try to negotiate a TLS this server cannot offer.
            return "jdbc:mariadb://127.0.0.1:" + port + "/?connectTimeout=" + connectTimeoutMillis
                    + "&sslMode=disable";
        }

        /** The one directory inside {@link #directory()} that holds {@code bin/mariadbd}. */
        private Path installationRoot() {
            if (!Files.isDirectory(directory)) {
                return null;
            }
            try (Stream<Path> files = Files.walk(directory, 4)) {
                return files.filter(Files::isRegularFile)
                        .filter(candidate -> "mariadbd".equals(String.valueOf(candidate.getFileName())))
                        .filter(candidate -> candidate.getParent() != null
                                && "bin".equals(String.valueOf(candidate.getParent().getFileName())))
                        .map(candidate -> candidate.getParent().getParent())
                        .findFirst()
                        .orElse(null);
            } catch (IOException e) {
                return null;
            }
        }

        private static Path binary(Path basedir, String name) {
            return basedir.resolve("bin").resolve(name);
        }

        /**
         * One of the installation's programs.
         *
         * <p>The server and its clients live in {@code bin/}, but {@code mariadb-install-db} is a shell
         * script and ships in {@code scripts/} - the bintar's own {@code INSTALL-BINARY} says so. Both are
         * looked for, and a missing one is a refusal rather than a command that fails later with a path.
         */
        private static Path tool(Path basedir, String name) throws IOException {
            Path inBin = binary(basedir, name);
            if (Files.isExecutable(inBin)) {
                return inBin;
            }
            Path inScripts = basedir.resolve("scripts").resolve(name);
            if (Files.isExecutable(inScripts)) {
                return inScripts;
            }
            throw new IOException("the MariaDB installation under " + basedir + " has no usable " + name);
        }

        /** True when both halves of a usable installation are in place. */
        private static boolean isInstallation(Path basedir) {
            return Files.isExecutable(binary(basedir, "mariadbd"))
                    && Files.isExecutable(basedir.resolve("scripts").resolve("mariadb-install-db"));
        }

        private static void waitForExit(long pid, Duration timeout) {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) {
                    return;
                }
                sleep(200);
            }
        }

        private static String tail(Path file) {
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                return String.join(" | ", lines.subList(Math.max(0, lines.size() - 5), lines.size()));
            } catch (IOException e) {
                return "no log was written to " + file;
            }
        }

        private static void deleteQuietly(Path path) {
            try {
                FileTree.deleteRecursively(path);
            } catch (IOException | IllegalArgumentException ignored) {
                // Best effort: a leftover file is replaced or removed by the next attempt.
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}