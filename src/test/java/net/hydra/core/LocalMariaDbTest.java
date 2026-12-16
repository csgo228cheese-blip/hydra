package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The local MariaDB, everything that can be checked without one.
 *
 * <p>The facts that cost money to get wrong live here as constants and parsers: which archive, which
 * digest, which refusal on an architecture that cannot run it, and where the installation, the data and
 * the pid file go. The lifecycle - fetch once, start once, keep one connection, stop on close - is
 * checked through {@link LocalMariaDb.Engine}, so a test never downloads 343 MB to prove that a second
 * request does not.
 */
class LocalMariaDbTest {

    private static final SecretBox SECRETS =
            new SecretBox("a master secret for the local database tests".getBytes(StandardCharsets.UTF_8));

    private static final LocalMariaDb.Fetcher NO_NETWORK = url -> {
        throw new IOException("this test does not download anything");
    };

    /** The bytes archive.mariadb.org published for 11.4.14, read on 2026-12-14. */
    private static final String PUBLISHED_CHECKSUMS = """
            6fa13ea11d07a53ae4795c8c3736dc5aa99c2ef22ece754cff07363dc1faba0d  mariadb-11.4.14-linux-systemd-x86_64.tar.gz
            36a0774832eda1f3dd270aabb2dd71782a1600ff0e9c9459b5d74385126f1d04  mariadb-11.4.14-linux-systemd-x86_64.tar.gz.asc
            """;

    // ---------------------------------------------------------------- what is downloaded

    @Test
    void itProvisionsTheLtsBintarAndTheChecksumPublishedBesideIt() {
        assertEquals("11.4.14", LocalMariaDb.RELEASE, "the 11.4 LTS line, which archive.mariadb.org keeps for ever");
        assertEquals("mariadb-11.4.14-linux-systemd-x86_64.tar.gz", LocalMariaDb.archiveFileName());
        assertEquals("https://archive.mariadb.org/mariadb-11.4.14/bintar-linux-systemd-x86_64/"
                + "mariadb-11.4.14-linux-systemd-x86_64.tar.gz", LocalMariaDb.archiveUrl());
        assertEquals("https://archive.mariadb.org/mariadb-11.4.14/bintar-linux-systemd-x86_64/sha256sums.txt",
                LocalMariaDb.checksumsUrl());
    }

    @Test
    void theChecksumListGivesTheDigestForTheArchiveAndNotForItsSignature() {
        assertEquals("6fa13ea11d07a53ae4795c8c3736dc5aa99c2ef22ece754cff07363dc1faba0d",
                LocalMariaDb.checksumIn(PUBLISHED_CHECKSUMS, "mariadb-11.4.14-linux-systemd-x86_64.tar.gz")
                        .orElseThrow());
        assertTrue(LocalMariaDb.checksumIn(PUBLISHED_CHECKSUMS, "mariadb-11.4.14-linux-systemd-x86_64.tar.gz.asc")
                        .isPresent(),
                "the signature is listed too, and it is a different digest");
        assertNotEquals(
                LocalMariaDb.checksumIn(PUBLISHED_CHECKSUMS, "mariadb-11.4.14-linux-systemd-x86_64.tar.gz").orElseThrow(),
                LocalMariaDb.checksumIn(PUBLISHED_CHECKSUMS, "mariadb-11.4.14-linux-systemd-x86_64.tar.gz.asc")
                        .orElseThrow());
    }

    @Test
    void aChecksumListThatDoesNotNameTheFileIsNotAChecksum() {
        assertEquals("a".repeat(64),
                LocalMariaDb.checksumIn("a".repeat(64) + "  v.zip\n", "v.zip").orElseThrow());
        assertEquals("a".repeat(64),
                LocalMariaDb.checksumIn("a".repeat(64) + " *v.zip\n", "v.zip").orElseThrow(),
                "GNU sha256sum writes a star for a binary-mode entry");
        assertEquals("a".repeat(64),
                LocalMariaDb.checksumIn("A".repeat(64) + "  v.zip\n", "v.zip").orElseThrow(),
                "an upper-case digest is normalised, so a comparison cannot miss it");
        assertTrue(LocalMariaDb.checksumIn("a".repeat(64) + "  v.zip\n", "other.zip").isEmpty());
        assertTrue(LocalMariaDb.checksumIn("not-a-digest  v.zip\n", "v.zip").isEmpty(),
                "a short or non-hex value must not be taken for a SHA-256");
        assertTrue(LocalMariaDb.checksumIn("", "v.zip").isEmpty());
        assertTrue(LocalMariaDb.checksumIn(null, "v.zip").isEmpty());
    }

    @Test
    void anArchitectureThatCannotRunItIsRefusedWithTheReason() {
        assertTrue(LocalMariaDb.refusalFor("Linux", "amd64").isEmpty(),
                "the container image is amd64, and that is what the bintar is built for");
        assertTrue(LocalMariaDb.refusalFor("linux", "x86_64").isEmpty());

        String aarch64 = LocalMariaDb.refusalFor("Linux", "aarch64").orElseThrow();
        assertTrue(aarch64.contains("x86_64"), aarch64);
        assertTrue(aarch64.contains("aarch64"), aarch64);
        assertTrue(LocalMariaDb.refusalFor("Linux", "arm64").isPresent(),
                "the JDK spells the same architecture arm64");

        String windows = LocalMariaDb.refusalFor("Windows 11", "amd64").orElseThrow();
        assertTrue(windows.contains("Linux"), windows);
    }

    // ---------------------------------------------------------------- where it lives

    @Test
    void theInstallationTheDataAndThePidFileAllLiveUnderRuntimeDb(@TempDir Path volume) {
        LocalMariaDb local = new LocalMariaDb(volume, CoreConfig.Database.forLocal(3307), SECRETS, NO_NETWORK,
                new FakeEngine());
        Path db = volume.resolve("runtime").resolve("db");

        assertEquals(db.resolve(LocalMariaDb.RELEASE), local.directory());
        assertEquals(db.resolve("data"), local.dataDirectory());
        assertEquals(db.resolve("mariadb.sock"), local.socketFile());
        assertEquals(db.resolve("mariadb.pid"), local.pidFile());
        assertEquals(db.resolve("mariadb.log"), local.logFile());
        assertEquals(3307, local.port());
    }

    @Test
    void itRefusesToBeBuiltForAModeOtherThanLocal(@TempDir Path volume) {
        assertThrows(IllegalArgumentException.class, () -> new LocalMariaDb(volume,
                CoreConfig.Database.forHost("db.internal", 3306, "root", "pw"), SECRETS, NO_NETWORK,
                new FakeEngine()));
    }

    // ---------------------------------------------------------------- the administrator

    @Test
    void theAdministratorIsGivenTheRightsThePanelNeedsAndOnlyOverLoopback() {
        assertEquals(List.of(
                "CREATE USER IF NOT EXISTS `hydra`@`localhost` IDENTIFIED BY 'p@ss'",
                "ALTER USER `hydra`@`localhost` IDENTIFIED BY 'p@ss'",
                "GRANT ALL PRIVILEGES ON *.* TO `hydra`@`localhost` WITH GRANT OPTION",
                "FLUSH PRIVILEGES"),
                LocalMariaDb.administratorStatements("hydra", "p@ss"));
        assertEquals("CREATE USER IF NOT EXISTS `hydra`@`localhost` IDENTIFIED BY 'a\\'b'",
                LocalMariaDb.administratorStatements("hydra", "a'b").get(0),
                "a quote in the password must not end the statement");
    }

    // ---------------------------------------------------------------- the lifecycle

    @Test
    void nothingRunsUntilADatabaseIsAskedForAndThenOnlyOnce(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);

        assertEquals(0, engine.downloads, "no screen, and no boot, may cost 343 MB");
        assertEquals(0, engine.starts, "an idle daemon is a cost the operator did not ask for");

        local.bringUp();
        local.bringUp();
        local.admin();

        assertEquals(1, engine.downloads, "the installation is fetched once");
        assertEquals(1, engine.initialises, "the data directory is created once");
        assertEquals(1, engine.starts, "and the server is started once, however many callers ask");
        assertEquals(1, engine.rootStatements.size(), "and the administrator is prepared once: " + engine.rootStatements);
    }

    @Test
    void preparingFetchesTheInstallationInTheBackgroundAndStartsNothing(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);

        LocalMariaDb.State started = local.prepareAsync();
        assertEquals(LocalMariaDb.State.FETCHING, started, "the answer is immediate: the fetch goes on without it");
        waitUntil(() -> local.state() == LocalMariaDb.State.READY, 5000);

        assertEquals(1, engine.downloads);
        assertEquals(0, engine.initialises, "no data directory is made until a database is asked for");
        assertEquals(0, engine.starts, "the daemon is what waits for a database, and preparing leaves it waiting");

        // And the tenth database asks for the same preparation rather than starting another fetch.
        assertEquals(LocalMariaDb.State.READY, local.prepareAsync());
        assertEquals(1, engine.downloads, "an engine is fetched once, never once per database");

        local.bringUp();

        assertEquals(1, engine.downloads, "nor is the work already done done again");
        assertEquals(1, engine.initialises);
        assertEquals(1, engine.starts);
    }

    @Test
    void aCrashIsHonestAndTheNextRequestStartsItAgain(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);
        local.bringUp();

        engine.running = false;   // the child process died

        local.bringUp();

        assertEquals(2, engine.starts, "a panic guard that refuses to restart is a database that stays down");
        assertEquals(1, engine.downloads, "the installation does not need fetching twice");
    }

    @Test
    void aServerApreviousCoreLeftRunningIsAdoptedAndNotStartedAgain(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        engine.downloaded = true;    // the core that started it also fetched and initialised it
        engine.initialised = true;
        engine.running = true;       // as found through the pid file a hot update leaves behind

        LocalMariaDb local = local(volume, engine);
        local.bringUp();

        assertEquals(0, engine.starts, "a second mariadbd would only fight the first for the port");
        assertEquals(0, engine.downloads, "an adopted server is already installed");
        assertEquals(0, engine.initialises, "and already has its data directory");
        assertEquals(1, engine.rootStatements.size(), "its administrator is still the one this configuration names");
    }

    @Test
    void aDroppedConnectionIsReplacedRatherThanKept(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);

        MySqlAdmin first = local.admin();
        assertSame(first, local.admin(), "the panel's several calls in one request share one connection");

        engine.usable = false;    // the server dropped it, as it does after a restart

        MySqlAdmin second = local.admin();
        assertNotEquals(first, second);
        assertEquals(2, engine.connects, "the next request works instead of answering 'refused' for ever");
    }

    @Test
    void closingTheCoreStopsTheServerItStarted(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);
        local.bringUp();

        local.close();

        assertEquals(1, engine.stops);
        assertFalse(local.isRunning());
    }

    @Test
    void closingSomethingThatWasNeverNeededProvisionsNothing(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();

        local(volume, engine).close();

        assertEquals(0, engine.starts);
        assertEquals(0, engine.downloads);
    }

    // ---------------------------------------------------------------- the sealed password

    @Test
    void theAdministratorPasswordIsSealedInTheConfigurationAndNeverInTheClear(@TempDir Path volume)
            throws Exception {
        Path configFile = writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        local(volume, engine).admin();

        String used = engine.passwords.get(0);
        String raw = Files.readString(configFile, StandardCharsets.UTF_8);
        String stored = JsonParser.parseString(raw).getAsJsonObject().getAsJsonObject("database")
                .get("password").getAsString();

        assertNotEquals(used, stored, "a copied configuration must not hand over the administrator");
        assertFalse(raw.contains(used), raw);
        assertEquals(used, SECRETS.open(stored), "and it is read back with this panel's own key");
        assertEquals("local", JsonParser.parseString(raw).getAsJsonObject().getAsJsonObject("database")
                .get("mode").getAsString(), "recording the password must not disturb the rest of the section");
    }

    @Test
    void aGeneratedPasswordSurvivesACoreRestart(@TempDir Path volume) throws Exception {
        Path configFile = writeLocalConfig(volume, 3307, null);
        FakeEngine first = new FakeEngine();
        local(volume, first).admin();
        String used = first.passwords.get(0);

        FakeEngine second = new FakeEngine();
        new LocalMariaDb(volume, CoreConfig.load(configFile, Map.of()).database(), SECRETS, NO_NETWORK, second)
                .admin();

        assertEquals(used, second.passwords.get(0),
                "the account exists on the server, so a restart must not mint a second password for it");
    }

    @Test
    void aPasswordSealedByAnotherKeyIsReplacedRatherThanFatal(@TempDir Path volume) throws Exception {
        SecretBox stranger = new SecretBox("a different panel key entirely".getBytes(StandardCharsets.UTF_8));
        Path configFile = writeLocalConfig(volume, 3307, stranger.seal("someone-elses-password"));
        FakeEngine engine = new FakeEngine();

        // The configuration is loaded, not rebuilt: the sealed value has to reach LocalMariaDb for the
        // replacement path to be the one under test at all.
        new LocalMariaDb(volume, CoreConfig.load(configFile, Map.of()).database(), SECRETS, NO_NETWORK, engine)
                .admin();

        String used = engine.passwords.get(0);
        assertNotEquals("someone-elses-password", used);
        assertEquals(used, SECRETS.open(JsonParser.parseString(Files.readString(configFile,
                        StandardCharsets.UTF_8))
                .getAsJsonObject().getAsJsonObject("database").get("password").getAsString()),
                "the account can be reset from the installation's own root account, so a replaced key costs"
                        + " a new password and not the server");
    }

    // ---------------------------------------------------------------- helpers

    private static LocalMariaDb local(Path volume, LocalMariaDb.Engine engine) {
        return new LocalMariaDb(volume, CoreConfig.Database.forLocal(3307), SECRETS, NO_NETWORK, engine);
    }

    private static Path writeLocalConfig(Path volume, int port, String sealedPassword) throws IOException {
        Path file = volume.resolve(CoreConfig.CONFIG_FILE_NAME);
        CoreConfig.Database database = sealedPassword == null
                ? CoreConfig.Database.forLocal(port)
                : new CoreConfig.Database("", CoreConfig.Database.DEFAULT_PORT, "", sealedPassword,
                        CoreConfig.Database.DEFAULT_LIMIT_PER_SERVER, "", 0, CoreConfig.Database.MODE_LOCAL, port);
        new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", "").withDatabase(database).save(file);
        return file;
    }

    /** An engine that counts what it was asked to do, so "once" and "again" are assertions. */
    @Test
    void aLocalDatabaseStopsItselfWhenNothingNeedsItAndStartsAgainOnTheNextRequest(@TempDir Path volume)
            throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);
        local.bringUp();

        local.watchIdle(java.time.Duration.ofMillis(300), () -> false);
        waitUntil(() -> engine.stops > 0, 5000);

        assertEquals(1, engine.stops, "an idle daemon is memory and a working set for nothing");
        assertFalse(local.isRunning());

        local.bringUp();

        assertEquals(2, engine.starts, "the next database operation starts it again, and the data is still there");
    }

    @Test
    void aRunningServerWithDatabasesKeepsItUp(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);
        local.bringUp();

        local.watchIdle(java.time.Duration.ofMillis(200), () -> true);
        Thread.sleep(1000);

        assertEquals(0, engine.stops, "a server that connects to it must not find it gone");
        assertTrue(local.isRunning());
    }

    @Test
    void aDatabaseOperationCountsAsUseToo(@TempDir Path volume) throws Exception {
        writeLocalConfig(volume, 3307, null);
        FakeEngine engine = new FakeEngine();
        LocalMariaDb local = local(volume, engine);
        local.bringUp();
        local.watchIdle(java.time.Duration.ofSeconds(1), () -> false);

        local.admin();
        Thread.sleep(600);

        assertEquals(0, engine.stops, "a panel working with databases keeps the database it is working with");

        waitUntil(() -> engine.stops > 0, 5000);

        assertEquals(1, engine.stops, "and it stops once the work has been over for longer than the grace");
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long milliseconds) throws Exception {
        long deadline = System.currentTimeMillis() + milliseconds;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
    }

    private static final class FakeEngine implements LocalMariaDb.Engine {

        private int downloads;
        private int initialises;
        private int starts;
        private int stops;
        private int connects;
        private boolean downloaded;
        private boolean initialised;
        private boolean running;
        private boolean usable = true;
        private final List<String> passwords = new ArrayList<>();
        private final List<List<String>> rootStatements = new ArrayList<>();
        private final Connection connection = recordingConnection();

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public void download(java.util.function.LongConsumer progress) {
            if (!downloaded) {
                downloaded = true;
                downloads++;
                progress.accept(1024);
            }
        }

        @Override
        public boolean isInstalled() {
            return downloaded;
        }

        @Override
        public void initialise() {
            if (!initialised) {
                initialised = true;
                initialises++;
            }
        }

        @Override
        public void start() {
            starts++;
            running = true;
        }

        @Override
        public void executeAsRoot(List<String> statements) {
            rootStatements.add(List.copyOf(statements));
        }

        @Override
        public Connection connect(String username, String password) {
            connects++;
            passwords.add(password);
            return connection;
        }

        @Override
        public void stop() {
            stops++;
            running = false;
        }

        private Connection recordingConnection() {
            ClassLoader loader = LocalMariaDbTest.class.getClassLoader();
            Statement statement = (Statement) Proxy.newProxyInstance(loader, new Class<?>[]{Statement.class},
                    (proxy, method, args) -> defaultValue(method.getReturnType()));
            return (Connection) Proxy.newProxyInstance(loader, new Class<?>[]{Connection.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "isValid" -> usable;
                        case "createStatement" -> statement;
                        case "toString" -> "recording-connection";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        return null;
    }
}
