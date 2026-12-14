package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the panel remembers about the databases it allocated, and the one rule that decides their names.
 *
 * <p>The two things worth protecting here are the password - a database credential that has to be shown
 * and re-read, so it is sealed on disk rather than readable in a backup - and the row/name bookkeeping
 * that keeps two servers from being handed the same schema.
 */
class DatabasesTest {

    private static final SecretBox SECRETS =
            new SecretBox("a master secret for the database tests".getBytes(StandardCharsets.UTF_8));

    @Test
    void nameForBuildsUpstreamsShapeAndClampsToExactlyFortyEight() {
        assertEquals("s7_world", Databases.nameFor("7", "world"), "a short request keeps its prefix and name");
        assertTrue(Databases.nameFor("7", "world").length() < Databases.MAX_NAME_LENGTH, "a short name is not padded");

        String longName = Databases.nameFor("7", "w".repeat(60));

        assertEquals(48, longName.length(), "the clamp is exact, prefix included");
        assertEquals("s7_" + "w".repeat(48 - "s7_".length()), longName);
    }

    @Test
    void aNameNeedsAServerToBelongTo() {
        assertThrows(IllegalArgumentException.class, () -> Databases.nameFor("   ", "world"));
    }

    @Test
    void recordStoresTheFullNameThePanelBuilt(@TempDir Path dir) {
        Databases databases = new Databases(dir.resolve("databases.json"), SECRETS);

        Database row = databases.record("9", Databases.nameFor("9", "creative"), "%", "u_a", "pw", "h", 3306);

        assertEquals("s9_creative", row.name(), "the name is stored as given, never derived a second time");
    }

    @Test
    void recordingSealsThePasswordOnDisk(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("databases.json");
        Databases databases = new Databases(file, SECRETS);

        Database recorded = databases.record("srv1", Databases.nameFor("srv1", "creative"), "%", "u_srv1_abc",
                "p@ssw0rd!", "db.example.com", 3307);

        String raw = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(raw.contains("p@ssw0rd!"), "a copied databases.json must not hand over the password");
        assertFalse(raw.contains("p@ss"), raw);

        Database found = new Databases(file, SECRETS).find("srv1", recorded.id()).orElseThrow();
        assertEquals("p@ssw0rd!", found.password(), "the plaintext is recovered on the way back in");
        assertEquals(recorded, found);
    }

    @Test
    void theRemoteAndEverythingElseRoundTripExactly(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("databases.json");
        Databases databases = new Databases(file, SECRETS);

        Database recorded = databases.record("srv2", Databases.nameFor("srv2", "reports"), "10.0.0.%",
                "u_srv2_xyz", "secret", "10.1.2.3", 3306);

        Database found = new Databases(file, SECRETS).find("srv2", recorded.id()).orElseThrow();
        assertEquals("10.0.0.%", found.remote(), "a MySQL host pattern is kept as the operator wrote it");
        assertEquals("10.1.2.3", found.host());
        assertEquals(3306, found.port());
        assertEquals(recorded.name(), found.name());
        assertEquals(recorded.username(), found.username());
        assertEquals(recorded.instanceId(), found.instanceId());
        assertTrue(found.createdAtMillis() > 0);
    }

    @Test
    void aServerCannotHaveOneDatabaseTwice(@TempDir Path dir) {
        Databases databases = new Databases(dir.resolve("databases.json"), SECRETS);
        String name = Databases.nameFor("srv3", "world");
        databases.record("srv3", name, "%", "u_a", "pw", "h", 3306);

        assertThrows(IllegalArgumentException.class,
                () -> databases.record("srv3", name, "%", "u_b", "pw", "h", 3306));

        assertEquals(1, databases.forInstance("srv3").size(), "the refused row must not have been kept");
    }

    @Test
    void deletingOneDatabaseLeavesTheOthers(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("databases.json");
        Databases databases = new Databases(file, SECRETS);
        Database first = databases.record("srv4", Databases.nameFor("srv4", "alpha"), "%", "u_a", "pw", "h", 3306);
        Database second = databases.record("srv4", Databases.nameFor("srv4", "beta"), "%", "u_b", "pw", "h", 3306);
        assertNotEquals(first.id(), second.id(), "each row has its own handle");

        databases.remove("srv4", first.id());

        Databases reloaded = new Databases(file, SECRETS);
        assertEquals(List.of(second.id()), reloaded.forInstance("srv4").stream().map(Database::id).toList());
        assertTrue(reloaded.find("srv4", first.id()).isEmpty());
    }

    @Test
    void aDatabaseOutlivesTheServerItBelongedTo(@TempDir Path dir) {
        Databases databases = new Databases(dir.resolve("databases.json"), SECRETS);
        Database row = databases.record("gone", Databases.nameFor("gone", "world"), "%", "u_gone", "pw", "h", 3306);

        // The core deletes that server; nothing here is told, because the administration page still lists
        // every database this host holds. Only an explicit remove takes one away.
        assertEquals(List.of(row.id()), databases.all().stream().map(Database::id).toList());
    }

    @Test
    void aRemovalForAnotherServerIsABenignNoOp(@TempDir Path dir) {
        Databases databases = new Databases(dir.resolve("databases.json"), SECRETS);
        Database row = databases.record("srv5", Databases.nameFor("srv5", "mine"), "%", "u_a", "pw", "h", 3306);

        databases.remove("srv6", row.id());
        databases.remove("srv5", "does-not-exist");

        assertEquals(1, databases.all().size(), "a repeated or foreign delete must not remove anything");
    }

    @Test
    void forInstanceAndFindDoNotLeakAcrossServers(@TempDir Path dir) {
        Databases databases = new Databases(dir.resolve("databases.json"), SECRETS);
        Database one = databases.record("srv7", Databases.nameFor("srv7", "one"), "%", "u_7", "pw", "h", 3306);
        databases.record("srv8", Databases.nameFor("srv8", "two"), "%", "u_8", "pw", "h", 3306);

        assertEquals(1, databases.forInstance("srv7").size());
        assertEquals(2, databases.all().size());
        assertTrue(databases.find("srv8", one.id()).isEmpty(), "another server must not see this row");
    }

    @Test
    void rotatingAPasswordReplacesOnlyThatSealedValue(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("databases.json");
        Databases databases = new Databases(file, SECRETS);
        Database first = databases.record("srv9", Databases.nameFor("srv9", "keep"), "%", "u_k", "old-password",
                "h", 3306);
        Database second = databases.record("srv9", Databases.nameFor("srv9", "rotate"), "%", "u_r", "second-old",
                "h", 3306);

        Database rotated = databases.replacePassword("srv9", second.id(), "brand-new-password");
        assertEquals("brand-new-password", rotated.password());

        String raw = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(raw.contains("brand-new-password"), raw);

        Databases reloaded = new Databases(file, SECRETS);
        assertEquals("brand-new-password", reloaded.find("srv9", second.id()).orElseThrow().password());
        assertEquals("old-password", reloaded.find("srv9", first.id()).orElseThrow().password());
        assertThrows(IllegalArgumentException.class,
                () -> reloaded.replacePassword("srv10", second.id(), "someone-elses"));
    }

    @Test
    void nothingSealedWithAnotherKeyIsSilentlyShown(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("databases.json");
        Databases databases = new Databases(file, SECRETS);
        Database recorded = databases.record("srv11", Databases.nameFor("srv11", "world"), "%", "u_a", "pw", "h", 3306);
        // The file survives, but the secret file was replaced: the row is unreadable, not plaintext.
        SecretBox stranger = new SecretBox("a different panel key entirely".getBytes(StandardCharsets.UTF_8));

        Databases reloaded = new Databases(file, stranger);

        assertTrue(reloaded.find("srv11", recorded.id()).isEmpty());
        assertFalse(reloaded.recoveryReport().isEmpty(), "the operator has to be told what was dropped");
    }

    // ---------------------------------------------------------------- configuration

    @Test
    void theDatabaseSectionIsReadFromTheConfigFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        Files.writeString(file, """
                {"listenHost":"0.0.0.0","listenPort":8080,"primaryPort":25565,"memoryLimitMb":0,
                 "panelUrl":"","nodeToken":"","database":{"host":"db.internal","port":3307,
                 "username":"root","password":"s3cret","limitPerServer":5,
                 "publicHost":"db.example.com","publicPort":3307}}
                """);

        CoreConfig.Database database = CoreConfig.load(file, Map.of()).database();

        assertTrue(database.isConfigured());
        assertEquals("db.internal", database.host());
        assertEquals(3307, database.port());
        assertEquals("root", database.username());
        assertEquals("s3cret", database.password());
        assertEquals(5, database.limitPerServer());
        assertEquals("db.example.com", database.publicHostOr("ignored"));
        assertEquals(3307, database.publicPort());
    }

    @Test
    void aBareDatabaseSectionGetsMysqlDefaults(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        Files.writeString(file, "{\"listenPort\":8080,\"primaryPort\":25565,\"database\":{\"host\":\"db.internal\"}}");

        CoreConfig.Database database = CoreConfig.load(file, Map.of()).database();

        assertEquals(3306, database.port(), "an unset port falls back to MySQL's own");
        assertEquals(3, database.limitPerServer(), "an unset limit falls back to upstream's three");
        assertEquals(3306, database.publicPort(), "no published port means the host's own port");
        assertEquals("core.example.com", database.publicHostOr("core.example.com"),
                "no published host means the core's own public address");
    }

    @Test
    void theDatabaseSectionSurvivesSaveAndLoad(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        CoreConfig.Database database =
                new CoreConfig.Database("db.internal", 3307, "root", "pw", 5, "db.example.com", 3307);

        new CoreConfig("0.0.0.0", 8080, 25565, 0, List.of(), "", "").withDatabase(database).save(file);

        assertEquals(database, CoreConfig.load(file, Map.of()).database());
    }

    @Test
    void withNoDatabaseSectionTheFeatureIsOff(@TempDir Path dir) throws IOException {
        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), Map.of());

        assertFalse(config.database().isConfigured());
        assertEquals(CoreConfig.Database.DISABLED, config.database());
    }

    @Test
    void withDatabaseDisabledLeavesTheCoreWithoutMysql(@TempDir Path dir) throws IOException {
        // The test kit's own style: build a configuration by chaining, then turn the database off again.
        CoreConfig config = CoreConfig.load(dir.resolve("hydra-config.json"), Map.of())
                .withEmail(new CoreConfig.Email(false, new CoreConfig.Smtp("mail.example.com", 587, "", "", "from@example.com", "HYDRA", CoreConfig.Smtp.Security.STARTTLS)))
                .withDatabase(new CoreConfig.Database("db.internal", 3306, "root", "pw", 3, "", 0))
                .withDatabase(CoreConfig.Database.DISABLED);

        assertFalse(config.database().isConfigured(), "DISABLED is a blank host, so the panel has no MySQL");
        assertEquals("", config.database().host());
    }

    @Test
    void theForHostFactoriesCarryTheDefaultsAndTheGivenPublicAddress() {
        CoreConfig.Database derived = CoreConfig.Database.forHost("db.internal", 3306, "root", "pw");
        assertTrue(derived.isConfigured());
        assertEquals(3, derived.limitPerServer(), "the four-argument factory is upstream's three per server");
        assertEquals("core.example.com", derived.publicHostOr("core.example.com"),
                "no public host was given, so the core's own address is used");
        assertEquals(3306, derived.publicPort(), "no public port was given, so the host's own port is used");

        CoreConfig.Database explicit =
                CoreConfig.Database.forHost("db.internal", 3307, "root", "pw", 5, "db.example.com", 3308);
        assertTrue(explicit.isConfigured());
        assertEquals("db.example.com", explicit.publicHostOr("fallback"), "a given public host is kept exactly");
        assertEquals(3308, explicit.publicPort());
        assertEquals(5, explicit.limitPerServer());
    }

    // ---------------------------------------------------------------- local mode

    @Test
    void localModeIsOptInAndNeedsNoHost(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        Files.writeString(file, "{\"listenPort\":8080,\"primaryPort\":25565,"
                + "\"database\":{\"mode\":\"local\",\"localPort\":3308}}");

        CoreConfig.Database database = CoreConfig.load(file, Map.of()).database();

        assertTrue(database.isLocal());
        assertTrue(database.isConfigured(), "a core running its own server has databases to allocate");
        assertEquals("", database.host());
        assertEquals(3308, database.localPort());
        assertEquals(3308, database.publicPort(), "a plugin is told the local server's own port");
        assertEquals("core.example.com", database.publicHostOr("core.example.com"));
        assertEquals(3, database.limitPerServer());
    }

    @Test
    void withNoDatabaseSectionLocalModeIsNotTurnedOn(@TempDir Path dir) throws IOException {
        CoreConfig.Database database = CoreConfig.load(dir.resolve("hydra-config.json"), Map.of()).database();

        assertFalse(database.isLocal(), "an implicit local mode would start an idle daemon, and about"
                + " 343 MB of download, for an installation that never asked for one");
        assertFalse(database.isConfigured());
    }

    @Test
    void aLocalModeSectionRoundTripsThroughSaveAndLoad(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        CoreConfig.Database database = CoreConfig.Database.forLocal(3309);

        new CoreConfig("0.0.0.0", 8080, 25565, 0, List.of(), "", "").withDatabase(database).save(file);

        assertEquals(database, CoreConfig.load(file, Map.of()).database());
    }

    @Test
    void forLocalDefaultsToMysqlsOwnPortAndPublishesIt() {
        CoreConfig.Database database = CoreConfig.Database.forLocal();

        assertTrue(database.isLocal());
        assertEquals(CoreConfig.Database.MODE_LOCAL, database.mode());
        assertEquals(3306, database.localPort());
        assertEquals(3306, database.publicPort(), "the constructed record keeps its accessors and components equal");
    }

    @Test
    void theModeIsReadLenientlyAndAnUnknownOneIsRefused() {
        CoreConfig.Database explicit = new CoreConfig.Database("db.internal", 3306, "root", "pw", 3, "", 0,
                "External", 3306);
        assertFalse(explicit.isLocal());
        assertEquals(CoreConfig.Database.MODE_EXTERNAL, explicit.mode(), "a hand-written case is normalised");

        assertThrows(IllegalArgumentException.class, () -> new CoreConfig.Database("", 3306, "", "", 3, "", 0,
                "sqlite", 3306), "a mode this core does not know is refused rather than guessed at");
    }

    @Test
    void anUnknownModeInTheFileIsARefusalAndNotASilentlyExternalCore(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("hydra-config.json");
        Files.writeString(file, "{\"listenPort\":8080,\"primaryPort\":25565,"
                + "\"database\":{\"host\":\"db.internal\",\"mode\":\"sqlite\"}}");

        assertThrows(IOException.class, () -> CoreConfig.load(file, Map.of()));
    }

    @Test
    void aSectionThatNamesAHostAndAsksForLocalModeIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new CoreConfig.Database("db.internal", 3306, "root",
                "pw", 3, "", 0, "local", 3306));
    }
}
