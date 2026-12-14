package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import net.hydra.core.Core;
import net.hydra.core.CoreConfig;
import net.hydra.core.Database;
import net.hydra.core.Databases;
import net.hydra.core.MySqlAdmin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real thing: deleting a server takes its databases out of a real MySQL/MariaDB host.
 *
 * <p>Tagged {@code live} and skipped unless a host is named, so the suite never needs a database server of
 * its own: {@code -Dhydra.live.mysqlHost=127.0.0.1 -Dhydra.live.mysqlPort=3306 -Dhydra.live.mysqlUser=root
 * -Dhydra.live.mysqlPassword=…}. The account has to be allowed to create and drop databases and users, which
 * is what the core asks of the account in a configuration file.
 *
 * <p>Nothing here is answered by our own code where the server can answer instead: "the schema is gone" and
 * "the account is gone" are looked up in {@code information_schema} and {@code mysql.user} over a connection
 * of the test's own, so the claim is the server's, not ours. No process, and therefore no Minecraft server, is
 * involved: what is being tested is the deletion path, not the runtime.
 */
@Tag("live")
@EnabledIfSystemProperty(named = "hydra.live.mysqlHost", matches = ".+")
class LiveDatabaseDeletionTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private static String host() {
        return System.getProperty("hydra.live.mysqlHost");
    }

    private static int port() {
        return Integer.parseInt(System.getProperty("hydra.live.mysqlPort", "3306"));
    }

    private static String user() {
        return System.getProperty("hydra.live.mysqlUser", "root");
    }

    private static String password() {
        return System.getProperty("hydra.live.mysqlPassword", "");
    }

    private static String jdbc() {
        return "jdbc:mariadb://" + host() + ":" + port() + "/?connectTimeout=10000";
    }

    /** What the core would be configured with, with the password the operator put there. */
    private static CoreConfig.Database configured(String withPassword) {
        return CoreConfig.Database.forHost(host(), port(), user(), withPassword, 3, host(), port());
    }

    private static Core.RuntimeFactory noProcesses() {
        return (instance, directory) -> {
            throw new IOException("no processes in this test");
        };
    }

    private static int count(String query, String value) throws Exception {
        try (Connection connection = DriverManager.getConnection(jdbc(), user(), password());
             PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, value);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /** Asked of the server, not of the store: a record saying it is gone proves nothing. */
    private static boolean schemaExists(String schema) throws Exception {
        return count("SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?", schema) > 0;
    }

    private static boolean accountExists(String account) throws Exception {
        return count("SELECT COUNT(*) FROM mysql.user WHERE User = ?", account) > 0;
    }

    @Test
    void deletingAServerReallyDropsItsDatabasesFromTheHost(@TempDir Path root) throws Exception {
        panel = PanelTestKit.start(root, noProcesses(), configured(password()),
                MySqlAdmin.overJdbc(jdbc(), user(), password()));
        panel.createServer("survival");
        panel.loginAsOwner();
        List<String[]> created = new ArrayList<>();
        for (String requested : List.of("one", "two")) {
            JsonObject attributes = panel.json(panel.post("/api/client/servers/survival/databases",
                    "{\"database\":\"" + requested + "\"}")).getAsJsonObject("attributes");
            created.add(new String[]{attributes.get("name").getAsString(),
                    attributes.get("username").getAsString()});
        }
        for (String[] database : created) {
            assertTrue(schemaExists(database[0]), database[0] + " exists before its server is deleted");
            assertTrue(accountExists(database[1]), database[1] + " exists before its server is deleted");
        }

        HttpResponse<String> deletion = panel.delete("/api/client/servers/survival");

        assertEquals(204, deletion.statusCode(), deletion.body());
        for (String[] database : created) {
            assertFalse(schemaExists(database[0]), "the schema went with the server: " + database[0]);
            assertFalse(accountExists(database[1]), "and so did the account that reached it: " + database[1]);
        }
        assertTrue(PanelTestKit.storedDatabases(root).isEmpty(), "and the store forgets them with the server");
        assertTrue(panel.activity().recent("server:delete", 10).stream()
                        .anyMatch(entry -> entry.description().contains("and its 2 database(s)")),
                "the log says so as well: " + panel.activity().recent("server:delete", 10));
    }

    @Test
    void keepingThemLeavesThemInTheHostUntilTheCleanupIsAsked(@TempDir Path root) throws Exception {
        MySqlAdmin sql = MySqlAdmin.overJdbc(jdbc(), user(), password());
        panel = PanelTestKit.start(root, noProcesses(), configured(password()), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        JsonObject attributes = panel.json(panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"kept\"}")).getAsJsonObject("attributes");
        String schema = attributes.get("name").getAsString();
        String account = attributes.get("username").getAsString();

        assertEquals(204, panel.delete("/api/client/servers/survival?keep_databases=1").statusCode());

        assertTrue(schemaExists(schema), "asked to keep it, so it is still on the host: " + schema);
        assertTrue(accountExists(account), "with the account that reaches it: " + account);
        assertEquals(1, PanelTestKit.storedDatabases(root).size(), "and the record that finds it again");

        HttpResponse<String> cleared = panel.delete("/api/client/databases/orphans");

        assertEquals(200, cleared.statusCode(), cleared.body());
        assertEquals(1, panel.json(cleared).getAsJsonArray("dropped").size(), cleared.body());
        assertFalse(schemaExists(schema), "the cleanup dropped it for real");
        assertFalse(accountExists(account));
        assertTrue(PanelTestKit.storedDatabases(root).isEmpty());
    }

    @Test
    void aHostThatRefusesTheConnectionLeavesTheRecordAndTheCleanupFinishesIt(@TempDir Path root) throws Exception {
        // The record is made while the host answers, and then the panel is given a configuration whose
        // credentials the host refuses - which is what a host that is down (or a password that was changed
        // behind the core's back) looks like from here. Deleting the server must not depend on it.
        MySqlAdmin sql = MySqlAdmin.overJdbc(jdbc(), user(), password());
        panel = PanelTestKit.start(root, noProcesses(), configured(password()), sql);
        panel.createServer("survival");
        panel.loginAsOwner();
        JsonObject attributes = panel.json(panel.post("/api/client/servers/survival/databases",
                "{\"database\":\"stranded\"}")).getAsJsonObject("attributes");
        String schema = attributes.get("name").getAsString();
        String account = attributes.get("username").getAsString();
        panel.close();

        panel = PanelTestKit.start(root, noProcesses(), configured("a password the host never heard of"), null);
        panel.loginAsOwner();

        HttpResponse<String> deletion = panel.delete("/api/client/servers/survival");

        assertEquals(204, deletion.statusCode(), deletion.body());
        assertTrue(schemaExists(schema), "a host that cannot be talked to cannot drop anything");
        assertEquals(1, PanelTestKit.storedDatabases(root).size(),
                "so the record is kept: it is the only pointer left to the schema");
        String told = panel.activity().recent("server:delete", 10).get(0).description();
        assertTrue(told.contains("could not be dropped"), told);
        assertTrue(told.contains(schema), "and it names what is still there: " + told);

        panel.close();
        panel = PanelTestKit.start(root, noProcesses(), configured(password()), null);
        panel.loginAsOwner();

        HttpResponse<String> cleared = panel.delete("/api/client/databases/orphans");

        assertEquals(200, cleared.statusCode(), cleared.body());
        assertEquals(1, panel.json(cleared).getAsJsonArray("dropped").size(), cleared.body());
        assertFalse(schemaExists(schema), "the host is answering again, so the job gets finished");
        assertFalse(accountExists(account));
        assertTrue(PanelTestKit.storedDatabases(root).isEmpty());
    }
}
