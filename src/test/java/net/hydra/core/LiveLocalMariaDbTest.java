package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real thing: MariaDB downloaded from archive.mariadb.org, verified, unpacked, initialised, started,
 * used through {@link MySqlAdmin} and through a plugin's own JDBC connection, rotated, dropped and stopped.
 *
 * <p>Tagged {@code live}: it downloads about 343 MB and unpacks about 1.1 GB. It takes a free port rather
 * than a fixed one, because the only other MariaDB on the machine running this belongs to somebody else.
 * The point is that nothing is faked: the SQL goes through the real driver to the real server, and the
 * account the panel creates connects over TCP exactly as a Minecraft plugin would.
 */
@Tag("live")
class LiveLocalMariaDbTest {

    @Test
    void aLocalMariaDbIsProvisionedStartedUsedRotatedAndStopped(@TempDir Path volume) throws Exception {
        int port = freePort();
        Path configFile = volume.resolve(CoreConfig.CONFIG_FILE_NAME);
        CoreConfig.Database database = CoreConfig.Database.forLocal(port);
        new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", "").withDatabase(database).save(configFile);

        SecretBox secrets = new SecretBox("the live local database test key".getBytes(StandardCharsets.UTF_8));
        LocalMariaDb local = LocalMariaDb.overHttp(volume, database, secrets);

        assertFalse(local.isRunning(), "nothing is running before a database is asked for");

        try {
            MySqlAdmin admin = local.admin();
            admin.ping();
            System.out.println("[live] local MariaDB is up on port " + local.port() + "; installation at "
                    + local.directory() + ", data at " + local.dataDirectory());
            System.out.println("[live] installation is " + (FileTree.size(local.directory()) / (1024 * 1024))
                    + " MB, data is " + (FileTree.size(local.dataDirectory()) / (1024 * 1024)) + " MB");
            System.out.println("[live] idle resident memory: " + residentMb(local.pidFile()) + " MB");
            assertTrue(local.isRunning(), "the core's own server must be up after the first database");

            admin.createDatabase("s1_creative");
            String password = admin.newPassword();
            admin.createUser("u1_live", "%", password);
            admin.grant("s1_creative", "u1_live", "%");
            System.out.println("[live] created s1_creative and u1_live, granted");

            // A plugin's connection: real driver, real TCP, the account the panel just made.
            try (Connection plugin = pluginConnection(port, "s1_creative", "u1_live", password);
                 Statement statement = plugin.createStatement()) {
                statement.execute("CREATE TABLE players (name VARCHAR(32) NOT NULL)");
                statement.execute("INSERT INTO players (name) VALUES ('operator')");
                try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM players")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1), "a plugin must be able to write and read its own table");
                }
            }
            System.out.println("[live] a plugin connected as u1_live over TCP and used its database");

            String rotated = "rotated-" + password;
            admin.alterPassword("u1_live", "%", rotated);
            assertThrows(SQLException.class, () -> pluginConnection(port, "s1_creative", "u1_live", password),
                    "the old password must stop working once the panel rotates it");
            try (Connection afterRotation = pluginConnection(port, "s1_creative", "u1_live", rotated);
                 Statement statement = afterRotation.createStatement()) {
                statement.execute("SELECT 1");
            }
            System.out.println("[live] rotation: the old password is refused and the new one connects");

            admin.dropUser("u1_live", "%");
            admin.dropDatabase("s1_creative");
            System.out.println("[live] dropped the database and its user");
        } finally {
            local.close();
        }

        assertFalse(local.isRunning(), "closing the core must stop the server it started");

        String raw = Files.readString(configFile, StandardCharsets.UTF_8);
        String sealed = JsonParser.parseString(raw).getAsJsonObject().getAsJsonObject("database")
                .get("password").getAsString();
        String password = secrets.open(sealed);
        assertNotEquals(password, sealed, "the stored value is the sealed form, not the password");
        assertFalse(raw.contains(password), "the configuration must not hold the administrator's password");
        assertTrue(password.length() >= 24, "and it reads back as the generated administrator password");
        System.out.println("[live] the administrator password is sealed in " + configFile.getFileName());
    }

    /** The connection a Minecraft plugin would open: TCP, the plugin's own database and account. */
    private static Connection pluginConnection(int port, String database, String username, String password)
            throws SQLException {
        return DriverManager.getConnection("jdbc:mariadb://127.0.0.1:" + port + "/" + database
                + "?connectTimeout=10000&sslMode=disable", username, password);
    }

    /**
     * What the running server costs, read from the kernel rather than guessed: the number the
     * documentation quotes as the memory an operator pays for local mode.
     */
    private static long residentMb(Path pidFile) throws Exception {
        long pid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).strip());
        for (String line : Files.readAllLines(Path.of("/proc/" + pid + "/status"), StandardCharsets.UTF_8)) {
            if (line.startsWith("VmRSS:")) {
                return Long.parseLong(line.replaceAll("[^0-9]", "")) / 1024;
            }
        }
        throw new IllegalStateException("no VmRSS in /proc/" + pid + "/status");
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(false);
            return socket.getLocalPort();
        }
    }
}
