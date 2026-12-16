package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.hydra.core.CoreConfig;
import net.hydra.core.Database;
import net.hydra.core.MySqlAdmin;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The databases screen: what the interface reads, what this core does to MySQL because of it, and who is
 * allowed to ask.
 *
 * <p>No database server is involved. The MySQL side is behind {@link MySqlAdmin}, so a fake records the
 * statements the panel wanted and can be made to fail where a real server would; the SQL itself is pinned in
 * {@code MySqlAdminTest}, and the store in {@code DatabasesTest}.
 */
class DatabasesPanelTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    /** A MySQL host that answers in memory, and fails where a test tells it to. */
    private static final class FakeMySql implements MySqlAdmin {

        private final List<String> statements = new ArrayList<>();
        private String failingWith;
        private int passwords;

        @Override
        public void ping() throws IOException {
            failIfAsked("ping");
            statements.add("ping");
        }

        @Override
        public void createDatabase(String name) throws IOException {
            failIfAsked("createDatabase");
            statements.add("CREATE DATABASE " + name);
        }

        @Override
        public void createUser(String username, String remote, String password) throws IOException {
            failIfAsked("createUser");
            statements.add("CREATE USER " + username + "@" + remote + " IDENTIFIED BY " + password);
        }

        @Override
        public void grant(String name, String username, String remote) throws IOException {
            failIfAsked("grant");
            statements.add("GRANT ON " + name + " TO " + username + "@" + remote);
        }

        @Override
        public void alterPassword(String username, String remote, String password) throws IOException {
            failIfAsked("alterPassword");
            statements.add("ALTER USER " + username + "@" + remote + " IDENTIFIED BY " + password);
        }

        @Override
        public void dropDatabase(String name) throws IOException {
            failIfAsked("dropDatabase");
            statements.add("DROP DATABASE " + name);
        }

        @Override
        public void dropUser(String username, String remote) throws IOException {
            failIfAsked("dropUser");
            statements.add("DROP USER " + username + "@" + remote);
        }

        @Override
        public String usernameFor(String instanceId) {
            return "u" + instanceId + "_abc1234567";
        }

        @Override
        public String newPassword() {
            passwords++;
            return "secret-" + passwords + "!";
        }

        @Override
        public void close() {
            // Nothing to release: the fake holds nothing.
        }

        void failOn(String method) {
            this.failingWith = method;
        }

        List<String> statements() {
            return List.copyOf(statements);
        }

        private void failIfAsked(String method) throws IOException {
            if (method.equals(failingWith)) {
                throw new IOException("the fake refused to " + method);
            }
        }
    }

    private PanelTestKit start(Path root, CoreConfig.Database database, MySqlAdmin sql) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new IOException("no processes in this test");
        }, database, sql);
    }

    private static CoreConfig.Database configured(int limit) {
        return CoreConfig.Database.forHost("mysql.example.com", 3306, "hydra", "admin-password", limit,
                "mysql.example.com", 3306);
    }

    @Test
    void withNoHostConfiguredSqliteStillWorksAndAMySqlDatabaseIsRefused(@TempDir Path root) throws Exception {
        panel = start(root, CoreConfig.Database.DISABLED, null);
        panel.createServer("survival");
        panel.loginAsOwner();

        JsonObject server = panel.json(panel.get("/api/client/servers/survival"));

        // SQLite needs no host at all, so the screen is worth showing on a bare install; what is missing is the
        // MySQL engine, and asking for one says so instead of failing somewhere deeper.
        assertEquals(3, server.getAsJsonObject("attributes").getAsJsonObject("feature_limits")
                .get("databases").getAsInt(), "SQLite alone makes the database screen useful");

        HttpResponse<String> engines = panel.get("/api/client/databases/engines");
        assertEquals(200, engines.statusCode(), engines.body());
        assertTrue(engines.body().contains("\"sqlite\""), engines.body());
        assertTrue(!engines.body().contains("\"mysql\""), "no host, no MySQL engine: " + engines.body());

        HttpResponse<String> answer = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"123123\",\"engine\":\"mysql\"}");
        assertEquals(422, answer.statusCode(), answer.body());
        assertTrue(answer.body().contains("sqlite"), "the answer names what it can create: " + answer.body());
    }

    @Test
    void aDatabaseIsCreatedListedRotatedAndDeletedAndTheInterfaceGetsEveryShapeItReads(@TempDir Path root)
            throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> created = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"123123\",\"remote\":\"%\"}");

        assertEquals(200, created.statusCode(), created.body());
        JsonObject item = panel.json(created);
        assertEquals("server_database", item.get("object").getAsString());
        JsonObject attributes = item.getAsJsonObject("attributes");
        assertTrue(attributes.get("name").getAsString().startsWith("s"), "the name carries the server: "
                + attributes);
        assertTrue(attributes.get("name").getAsString().endsWith("_123123"), attributes.toString());
        assertEquals("u" + panel.core().instances().get(0).id() + "_abc1234567",
                attributes.get("username").getAsString());
        assertEquals("%", attributes.get("connections_from").getAsString());
        assertEquals("mysql.example.com", attributes.getAsJsonObject("host").get("address").getAsString());
        assertEquals(3306, attributes.getAsJsonObject("host").get("port").getAsInt());
        assertEquals(0, attributes.get("max_connections").getAsInt());
        assertEquals("secret-1!", attributes.getAsJsonObject("relationships").getAsJsonObject("password")
                .getAsJsonObject("attributes").get("password").getAsString(),
                "the connection dialog shows the password, so it travels with the item");

        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("CREATE DATABASE")), String.valueOf(sql.statements()));
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("CREATE USER")), String.valueOf(sql.statements()));
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("GRANT ON")), String.valueOf(sql.statements()));

        JsonObject listed = panel.json(panel.get("/api/client/servers/survival/databases"));
        assertEquals("list", listed.get("object").getAsString());
        assertEquals(1, listed.getAsJsonArray("data").size(), listed.toString());
        assertEquals(1, listed.getAsJsonObject("meta").getAsJsonObject("pagination").get("total").getAsInt());

        String id = attributes.get("id").getAsString();
        HttpResponse<String> rotated = panel.post(
                "/api/client/servers/survival/databases/" + id + "/rotate-password", "{}");

        assertEquals(200, rotated.statusCode(), rotated.body());
        String rotatedPassword = panel.json(rotated).getAsJsonObject("attributes").getAsJsonObject("relationships")
                .getAsJsonObject("password").getAsJsonObject("attributes").get("password").getAsString();
        assertNotEquals("secret-1!", rotatedPassword, "a rotation that returns the old password is not one");
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("ALTER USER")), String.valueOf(sql.statements()));

        HttpResponse<String> deleted = panel.delete("/api/client/servers/survival/databases/" + id);

        assertEquals(204, deleted.statusCode(), deleted.body());
        assertEquals(0, panel.json(panel.get("/api/client/servers/survival/databases"))
                .getAsJsonArray("data").size(), "and it is gone from the list");
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("DROP DATABASE")), String.valueOf(sql.statements()));
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("DROP USER")), String.valueOf(sql.statements()));
        assertTrue(panel.activity().recent("server:database.create", 10).stream()
                .anyMatch(entry -> entry.serverId().equals("survival")), "and the log says who asked");
    }

    @Test
    void theAllocatedLimitIsWhatTheServerObjectReportsAndWhatTheEndpointEnforces(@TempDir Path root)
            throws Exception {
        panel = start(root, configured(1), new FakeMySql());
        panel.createServer("survival");
        panel.loginAsOwner();

        assertEquals(1, panel.json(panel.get("/api/client/servers/survival")).getAsJsonObject("attributes")
                .getAsJsonObject("feature_limits").get("databases").getAsInt());

        assertEquals(200, panel.post("/api/client/servers/survival/databases", "{\"database\":\"one\"}")
                .statusCode());
        HttpResponse<String> tooMany = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"two\"}");

        assertEquals(400, tooMany.statusCode(), tooMany.body());
        assertTrue(tooMany.body().contains("limit has been reached"), tooMany.body());
        assertEquals(1, panel.json(panel.get("/api/client/servers/survival/databases"))
                .getAsJsonArray("data").size(), "and the refused one was not recorded");
    }

    @Test
    void aNameAlreadyInUseOnThisServerIsRefusedBeforeMySQLEverSeesIt(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"twice\"}");
        int before = sql.statements().size();

        HttpResponse<String> again = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"twice\"}");

        assertEquals(422, again.statusCode(), again.body());
        assertTrue(again.body().contains("already in use by this server"), again.body());
        assertEquals(before, sql.statements().size(), "MySQL was not asked twice: " + sql.statements());
    }

    @Test
    void anImpossibleNameIsRefusedWithTheRule(@TempDir Path root) throws Exception {
        panel = start(root, configured(3), new FakeMySql());
        panel.createServer("survival");
        panel.loginAsOwner();

        HttpResponse<String> bad = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"no spaces allowed\"}");

        assertEquals(422, bad.statusCode(), bad.body());
        assertTrue(bad.body().contains("alphanumeric"), bad.body());
    }

    @Test
    void whenMySQLRefusesHalfwayNothingIsLeftBehindAndTheOperatorIsTold(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        sql.failOn("grant");

        HttpResponse<String> failed = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"halfway\"}");

        assertEquals(502, failed.statusCode(), failed.body());
        assertTrue(failed.body().contains("the fake refused to grant"), failed.body());
        assertEquals(0, panel.json(panel.get("/api/client/servers/survival/databases"))
                .getAsJsonArray("data").size(), "a database that was never usable is not recorded");
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("DROP USER")),
                "the account it created on the way in is taken away again: " + sql.statements());
        assertTrue(sql.statements().stream().anyMatch(s -> s.startsWith("DROP DATABASE")),
                "and so is the schema: " + sql.statements());
    }

    @Test
    void somebodyWithNoDatabaseRightCannotSeeOrTouchThem(@TempDir Path root) throws Exception {
        panel = start(root, configured(3), new FakeMySql());
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER, Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/survival/databases").statusCode());
        assertEquals(403, panel.post("/api/client/servers/survival/databases", "{\"database\":\"bobs\"}")
                .statusCode());
        assertEquals(403, panel.delete("/api/client/servers/survival/databases/anything").statusCode());
    }

    @Test
    void aSubuserWithTheRightSeesThePasswordBecauseThatIsOneDecisionHere(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"shared\"}");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival",
                Set.of(Permission.DATABASES, Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        JsonObject listed = panel.json(panel.get("/api/client/servers/survival/databases"));

        assertEquals(1, listed.getAsJsonArray("data").size());
        assertTrue(listed.getAsJsonArray("data").get(0).getAsJsonObject()
                        .getAsJsonObject("attributes").getAsJsonObject("relationships").has("password"),
                "our DATABASES grant is one decision, and the interface asks for the password as part of it");
    }

    @Test
    void anAdministratorHandsOutAndWithdrawsInvitationCodes(@TempDir Path root) throws Exception {
        panel = start(root, CoreConfig.Database.DISABLED, null);
        panel.loginAsOwner();

        HttpResponse<String> created = panel.post("/api/client/invites",
                "{\"max_uses\":1,\"expires_in_days\":7}");

        assertEquals(201, created.statusCode(), created.body());
        JsonObject attributes = panel.json(created).getAsJsonObject("attributes");
        String code = attributes.get("code").getAsString();
        assertTrue(attributes.get("link").getAsString().endsWith("/auth/register?invite=" + code));
        assertEquals(1, attributes.get("remaining_uses").getAsInt());
        assertTrue(attributes.get("usable").getAsBoolean());

        JsonObject listed = panel.json(panel.get("/api/client/invites"));
        assertEquals(1, listed.getAsJsonArray("data").size(), listed.toString());

        assertEquals(204, panel.delete("/api/client/invites?code=" + code).statusCode());

        JsonObject after = panel.json(panel.get("/api/client/invites")).getAsJsonArray("data")
                .get(0).getAsJsonObject().getAsJsonObject("attributes");
        assertTrue(after.get("revoked").getAsBoolean());
        assertFalse(after.get("usable").getAsBoolean(), "a withdrawn code cannot register anybody");
    }

    @Test
    void onlyAnAdministratorMayHandOutCodes(@TempDir Path root) throws Exception {
        panel = start(root, CoreConfig.Database.DISABLED, null);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.POWER));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/invites").statusCode());
        assertEquals(403, panel.post("/api/client/invites", "{}").statusCode());
    }

    @Test
    void localModeMakesTheScreenAppearAndTheAdminPageSayWhichModeIsInPlay(@TempDir Path root) throws Exception {
        panel = start(root, CoreConfig.Database.forLocal(3307), null);
        panel.createServer("survival");
        panel.loginAsOwner();

        JsonObject server = panel.json(panel.get("/api/client/servers/survival"));

        assertEquals(3, server.getAsJsonObject("attributes").getAsJsonObject("feature_limits")
                .get("databases").getAsInt(), "a core running its own MariaDB has databases to allocate");

        HttpResponse<String> page = panel.get("/admin");

        assertEquals(200, page.statusCode(), page.body());
        assertTrue(page.body().contains("local MariaDB " + net.hydra.core.LocalMariaDb.RELEASE), page.body());
        assertTrue(page.body().contains("not started"),
                "nothing may be downloaded or started merely by opening the administration page: " + page.body());
    }

    @Test
    void theAdministrationPageAnswersWherePterodactylHasPicturesOfPhp(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"listed\"}");
        String code = panel.json(panel.post("/api/client/invites", "{\"max_uses\":1,\"expires_in_days\":7}"))
                .getAsJsonObject("attributes").get("code").getAsString();

        HttpResponse<String> page = panel.get("/admin");

        assertEquals(200, page.statusCode(), page.body());
        assertTrue(page.body().contains("<h1>Admin</h1>"), page.body());
        assertTrue(page.body().contains("Accounts"), page.body());
        assertTrue(page.body().contains(code),
                "the code that was handed out is on the page, so it can be passed on or withdrawn");
        assertTrue(page.body().contains("_listed"),
                "the databases this core handed out are listed too: " + page.body().length() + " bytes");
        assertTrue(page.body().contains("Recent activity"), page.body());
        assertTrue(page.body().contains("MySQL host"), page.body());
        assertTrue(page.body().contains("mysql.example.com:3306"), page.body());
        assertTrue(page.body().contains("href=\"/?new-server=1\""), "and the way to make a server");
    }

    @Test
    void theAdministrationPageIsNotForEverybody(@TempDir Path root) throws Exception {
        panel = start(root, CoreConfig.Database.DISABLED, null);

        HttpResponse<String> anonymous = panel.get("/admin");
        assertEquals(302, anonymous.statusCode());
        assertEquals("/auth/login", anonymous.headers().firstValue("Location").orElse(""));

        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/admin").statusCode(), "a user is told, not shown a 404");
        assertEquals(200, panel.get("/").statusCode(), "and the panel itself still works for them");
    }

    @Test
    void theDatabasesGoWithTheServerThatOwnedThem(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"one\"}");
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"two\"}");
        int before = sql.statements().size();

        HttpResponse<String> deletion = panel.delete("/api/client/servers/survival");

        assertEquals(204, deletion.statusCode(), deletion.body());
        List<String> afterwards = sql.statements().subList(before, sql.statements().size());
        assertEquals(2, afterwards.stream().filter(statement -> statement.startsWith("DROP DATABASE")).count(),
                "both schemas go, or they sit on a shared MySQL host for ever: " + sql.statements());
        assertEquals(2, afterwards.stream().filter(statement -> statement.startsWith("DROP USER")).count(),
                "and so do both accounts: " + sql.statements());
        assertTrue(PanelTestKit.storedDatabases(root).isEmpty(), "and the store forgets them with the server");
        assertTrue(panel.activity().recent("server:delete", 10).stream()
                        .anyMatch(entry -> entry.description().contains("and its 2 database(s)")),
                "the log says the databases went too: " + panel.activity().recent("server:delete", 10));
    }

    @Test
    void keepingTheDatabasesOfADeletedServerIsTheOperatorsChoice(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"kept\"}");
        int before = sql.statements().size();

        assertEquals(204, panel.delete("/api/client/servers/survival?keep_databases=1").statusCode());

        assertFalse(sql.statements().subList(before, sql.statements().size()).stream()
                        .anyMatch(statement -> statement.startsWith("DROP")),
                "asked to keep them, so MySQL is not told to drop anything: " + sql.statements());
        assertEquals(1, PanelTestKit.storedDatabases(root).size(),
                "the record is what lets the operator find the schema again");
        assertTrue(panel.activity().recent("server:delete", 10).stream()
                .anyMatch(entry -> entry.description().contains("database(s) were kept")));

        HttpResponse<String> page = panel.get("/admin");
        assertTrue(page.body().contains("server gone"), "the administration page says whose it was");
        assertTrue(page.body().contains("id=\"orphanDatabases\""), "and offers to finish the job");
    }

    @Test
    void aMySQLHostThatIsDownDoesNotStopAServerFromBeingDeleted(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        Path directory = panel.core().instanceDirectory("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"stranded\"}");
        sql.failOn("dropUser");

        HttpResponse<String> deletion = panel.delete("/api/client/servers/survival");

        assertEquals(204, deletion.statusCode(), deletion.body());
        assertFalse(Files.exists(directory), "the server's files are gone either way");
        assertEquals(1, PanelTestKit.storedDatabases(root).size(),
                "a schema that could not be dropped keeps its record: it is the only pointer left to it");
        String told = panel.activity().recent("server:delete", 10).get(0).description();
        assertTrue(told.contains("could not be dropped"), told);
        assertTrue(told.contains("the fake refused to dropUser"), "and why not: " + told);
        assertTrue(panel.get("/admin").body().contains("server gone"),
                "it is visible where somebody can finish the job");
    }

    @Test
    void theAdministrationPageFinishesOffDatabasesWhoseServerIsGone(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.createServer("creative");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"one\"}");
        panel.post("/api/client/servers/creative/databases", "{\"database\":\"two\"}");
        assertEquals(204, panel.delete("/api/client/servers/survival?keep_databases=1").statusCode());
        int before = sql.statements().size();

        HttpResponse<String> cleared = panel.delete("/api/client/databases/orphans");

        assertEquals(200, cleared.statusCode(), cleared.body());
        JsonObject answer = panel.json(cleared);
        assertEquals(1, answer.getAsJsonArray("dropped").size(), cleared.body());
        assertEquals(0, answer.getAsJsonArray("failed").size(), cleared.body());
        List<String> afterwards = sql.statements().subList(before, sql.statements().size());
        List<String> drops = afterwards.stream().filter(statement -> statement.startsWith("DROP")).toList();
        assertEquals(2, drops.size(), "one schema and one account, and nothing of the live server: " + afterwards);
        assertTrue(drops.stream().anyMatch(statement -> statement.startsWith("DROP DATABASE")), drops.toString());
        assertTrue(drops.stream().anyMatch(statement -> statement.startsWith("DROP USER")), drops.toString());
        List<Database> left = PanelTestKit.storedDatabases(root);
        assertEquals(1, left.size(), "a server that still exists keeps its database: " + left);
        assertEquals("creative", left.get(0).instanceId());
        assertTrue(panel.activity().recent("server:database.orphans.delete", 10).stream()
                .anyMatch(entry -> entry.description().contains("1 database(s)")), "and the log says so");
    }

    @Test
    void aHostThatIsStillDownIsReportedByTheCleanupRatherThanThrown(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        panel.post("/api/client/servers/survival/databases", "{\"database\":\"stranded\"}");
        assertEquals(204, panel.delete("/api/client/servers/survival?keep_databases=1").statusCode());
        sql.failOn("dropDatabase");

        HttpResponse<String> cleared = panel.delete("/api/client/databases/orphans");

        assertEquals(200, cleared.statusCode(), cleared.body());
        JsonObject answer = panel.json(cleared);
        assertEquals(0, answer.getAsJsonArray("dropped").size(), cleared.body());
        assertEquals(1, answer.getAsJsonArray("failed").size(), cleared.body());
        assertTrue(answer.get("reason").getAsString().contains("the fake refused to dropDatabase"),
                cleared.body());
        assertEquals(1, PanelTestKit.storedDatabases(root).size(),
                "and the record stays, so the next attempt has something to work with");
    }

    @Test
    void onlyAnAdministratorMayClearDatabasesWhoseServerIsGone(@TempDir Path root) throws Exception {
        panel = start(root, configured(3), new FakeMySql());
        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.login("bob", "another long password");

        assertEquals(403, panel.delete("/api/client/databases/orphans").statusCode());
    }

    /**
     * A connection the host has dropped is replaced, not kept for the life of the process.
     *
     * <p>That is what a restarted MySQL host looks like from here: the panel's cached connection is dead, and
     * holding on to it would break every database operation until somebody restarted the whole panel. The
     * rebuild is visible in the answer: the configured host does not exist in this test, so the request fails
     * while naming the connection it tried to make instead of failing on the operation over the dead one.
     */
    @Test
    void aConnectionTheHostDroppedIsNotReused(@TempDir Path root) throws Exception {
        FakeMySql sql = new FakeMySql();
        panel = start(root, configured(3), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        assertEquals(200, panel.post("/api/client/servers/survival/databases", "{\"database\":\"first\"}")
                .statusCode());

        sql.failOn("ping");
        HttpResponse<String> after = panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"second\"}");

        assertEquals(502, after.statusCode(), after.body());
        assertTrue(after.body().contains("could not connect to the MySQL/MariaDB server"),
                "the dead connection was thrown away and another one attempted: " + after.body());
        assertEquals(1, PanelTestKit.storedDatabases(root).size(),
                "and the database that was already there is untouched");
    }
}
