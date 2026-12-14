package net.hydra.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

/**
 * Everything SQL-shaped, behind an interface so tests never need a server.
 *
 * <p>This is the seam for database provisioning, and it has held: the panel talks to a MySQL/MariaDB
 * server an operator already runs, and to a MariaDB this core downloads and runs itself
 * ({@link LocalMariaDb}), through the same JDBC implementation and without the panel changing a line - 
 * the panel only ever sees this interface. It is also why the statements below are built by pure static
 * methods: their exact text can be asserted without a database anywhere in sight.
 *
 * <p>The statements are upstream Pterodactyl's, shape for shape. The panel's client area was written
 * against that contract, and a statement that differs - a missing privilege, a different quoting - is a
 * database the interface says exists and MySQL refuses to serve.
 *
 * <p>Identifiers are back-tick quoted and embedded back-ticks are doubled; the password is escaped into
 * a string literal rather than concatenated raw, because a password is a value an operator can choose
 * and a quote in it must never end the statement.
 */
public interface MySqlAdmin extends AutoCloseable {

    /** Fails when the server cannot be reached or the connection is no longer usable. */
    void ping() throws IOException;

    void createDatabase(String name) throws IOException;

    void createUser(String username, String remote, String password) throws IOException;

    /** Grants upstream's privilege set on the database to the user, then flushes. */
    void grant(String name, String username, String remote) throws IOException;

    void alterPassword(String username, String remote, String password) throws IOException;

    void dropDatabase(String name) throws IOException;

    void dropUser(String username, String remote) throws IOException;

    /**
     * {@code u<serverId>_} plus ten random alphanumerics, which is Pterodactyl's own shape.
     *
     * <p>The server id is clamped so the whole fits MySQL's 32-character user-name limit; the ten random
     * characters are left intact, because uniqueness lives in them and not in the id.
     */
    default String usernameFor(String instanceId) {
        return MySqlCredentials.usernameFor(instanceId);
    }

    /** Twenty-four characters carrying between two and six of {@code !@=.+^}. */
    default String newPassword() {
        return MySqlCredentials.newPassword();
    }

    /**
     * The same shape, for a caller that needs a password before it has an implementation to ask.
     *
     * <p>{@link LocalMariaDb} generates the password for its own administrator account the first time it
     * brings a server up, before there is a connection to call {@link #newPassword()} on, and its
     * credential must not be a second, differently-shaped kind.
     */
    static String newAccountPassword() {
        return MySqlCredentials.newPassword();
    }

    /** Closes the connection. A failed close cannot be recovered from, so it surfaces unchecked. */
    @Override
    void close();

    /**
     * Production wiring: a JDBC connection to the MySQL/MariaDB server named in the configuration.
     *
     * <p>The URL uses the MariaDB driver's own scheme, which speaks the MySQL wire protocol and therefore
     * reaches both MariaDB and MySQL; the driver is chosen for its licence, not for the server's brand.
     *
     * @throws IOException when the core has no database configured, is running its own (whose password is
     *                     sealed and only {@link LocalMariaDb} can open it), or the server cannot be reached
     */
    static MySqlAdmin overJdbc(CoreConfig.Database config) throws IOException {
        Objects.requireNonNull(config, "config");
        if (config.isLocal()) {
            throw new IOException("this core runs its own database server; its connection is built by"
                    + " LocalMariaDb, not from the configuration's sealed password");
        }
        if (!config.isConfigured()) {
            throw new IOException("this core has no MySQL/MariaDB host configured");
        }
        return overJdbc(urlFor(config.host(), config.port()), config.username(), config.password());
    }

    /**
     * The same, to a URL and account the caller already holds.
     *
     * <p>It exists for the local server: its administrator password is sealed in the configuration and
     * opened by {@link LocalMariaDb}, so the connection cannot be built from the configuration record the
     * panel holds.
     */
    static MySqlAdmin overJdbc(String url, String username, String password) throws IOException {
        try {
            Connection connection = DriverManager.getConnection(url, username, password);
            return new JdbcMySqlAdmin(connection);
        } catch (SQLException e) {
            throw new IOException("could not connect to the MySQL/MariaDB server at " + url + ": "
                    + e.getMessage(), e);
        }
    }

    /** The JDBC URL one host is reached on. One place, so both callers cannot drift apart. */
    private static String urlFor(String host, int port) {
        return "jdbc:mariadb://" + host + ":" + port + "/?connectTimeout=10000";
    }

    /** For tests, and for a caller that wants to run the statements somewhere else. */
    static MySqlAdmin over(Connection connection) {
        return new JdbcMySqlAdmin(connection);
    }

    // ---------------------------------------------------------------- statements

    /** The statements that create one database, in order. */
    static List<String> createDatabaseStatements(String name) {
        return List.of("CREATE DATABASE IF NOT EXISTS " + quoteIdentifier(name));
    }

    /** The statements that create one database user, in order. */
    static List<String> createUserStatements(String username, String remote, String password) {
        return List.of("CREATE USER " + quoteIdentifier(username) + "@" + quoteIdentifier(remote)
                + " IDENTIFIED BY " + quoteLiteral(password));
    }

    /** The statements that give one user its database, in order: the grant, then a flush. */
    static List<String> grantStatements(String name, String username, String remote) {
        return List.of(
                "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER, REFERENCES, INDEX, LOCK TABLES, "
                        + "CREATE ROUTINE, ALTER ROUTINE, EXECUTE, CREATE TEMPORARY TABLES, CREATE VIEW, "
                        + "SHOW VIEW, EVENT, TRIGGER ON " + quoteIdentifier(name) + ".* TO "
                        + quoteIdentifier(username) + "@" + quoteIdentifier(remote),
                "FLUSH PRIVILEGES");
    }

    /*
     * Password rotation uses ALTER USER, not SET PASSWORD ... = PASSWORD('...'). MySQL 8's SET PASSWORD
     * no longer accepts the PASSWORD() form at all, and its manual now names ALTER USER as the preferred
     * statement for assigning passwords; MariaDB's ALTER USER documents IDENTIFIED BY 'password' as well.
     * ALTER USER ... IDENTIFIED BY is therefore the one form both engines accept.
     */
    /** The statements that change one user's password, in order. */
    static List<String> alterPasswordStatements(String username, String remote, String password) {
        return List.of("ALTER USER " + quoteIdentifier(username) + "@" + quoteIdentifier(remote)
                + " IDENTIFIED BY " + quoteLiteral(password));
    }

    /** The statements that drop one database, in order. */
    static List<String> dropDatabaseStatements(String name) {
        return List.of("DROP DATABASE IF EXISTS " + quoteIdentifier(name));
    }

    /** The statements that drop one database user, in order. */
    static List<String> dropUserStatements(String username, String remote) {
        return List.of("DROP USER IF EXISTS " + quoteIdentifier(username) + "@" + quoteIdentifier(remote));
    }

    /** A back-tick-quoted identifier, with any embedded back-tick doubled. */
    static String quoteIdentifier(String raw) {
        String value = raw == null ? "" : raw;
        return "`" + value.replace("`", "``") + "`";
    }

    /**
     * A single-quoted string literal with back-slashes and quotes escaped. MySQL reads {@code \} as its
     * default escape character, so a value containing one must be doubled or the following character
     * would be swallowed.
     */
    static String quoteLiteral(String raw) {
        String value = raw == null ? "" : raw;
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '\'' || c == '\u0000') {
                out.append('\\');
            }
            out.append(c);
        }
        out.append('\'');
        return out.toString();
    }
}

/**
 * The JDBC implementation. Package-private: callers get it from {@link MySqlAdmin#over} or
 * {@link MySqlAdmin#overJdbc}, and never name the class.
 */
final class JdbcMySqlAdmin implements MySqlAdmin {

    private static final int PING_TIMEOUT_SECONDS = 5;

    private final Connection connection;

    JdbcMySqlAdmin(Connection connection) {
        this.connection = Objects.requireNonNull(connection, "connection");
    }

    @Override
    public void ping() throws IOException {
        try {
            if (!connection.isValid(PING_TIMEOUT_SECONDS)) {
                throw new IOException("the MySQL/MariaDB connection is no longer usable");
            }
        } catch (SQLException e) {
            throw new IOException("could not reach the MySQL/MariaDB server: " + e.getMessage(), e);
        }
    }

    @Override
    public void createDatabase(String name) throws IOException {
        run(MySqlAdmin.createDatabaseStatements(name), "create the database");
    }

    @Override
    public void createUser(String username, String remote, String password) throws IOException {
        run(MySqlAdmin.createUserStatements(username, remote, password), "create the database user");
    }

    @Override
    public void grant(String name, String username, String remote) throws IOException {
        run(MySqlAdmin.grantStatements(name, username, remote), "grant the database user");
    }

    @Override
    public void alterPassword(String username, String remote, String password) throws IOException {
        run(MySqlAdmin.alterPasswordStatements(username, remote, password), "change the database password");
    }

    @Override
    public void dropDatabase(String name) throws IOException {
        run(MySqlAdmin.dropDatabaseStatements(name), "drop the database");
    }

    @Override
    public void dropUser(String username, String remote) throws IOException {
        run(MySqlAdmin.dropUserStatements(username, remote), "drop the database user");
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new UncheckedIOException("could not close the MySQL/MariaDB connection", new IOException(e));
        }
    }

    private void run(List<String> statements, String what) throws IOException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            // The statement is deliberately absent from the message: createUser's carries the plaintext
            // password, and an exception message is exactly what ends up in a log or an error screen.
            throw new IOException("could not " + what + ": " + e.getMessage(), e);
        }
    }
}

/**
 * The shapes of the credentials this core mints, in one place so that every implementation of
 * {@link MySqlAdmin} produces the same values. Kept apart from the JDBC class so the shapes can be
 * checked without a connection.
 */
final class MySqlCredentials {

    /** Pterodactyl's alphabet for both a username suffix and a password's own characters. */
    private static final String ALPHANUMERIC = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    /** The six characters upstream sprinkles in so a password satisfies stricter MySQL hosts. */
    private static final String SPECIALS = "!@=.+^";

    private static final int USERNAME_RANDOM_LENGTH = 10;
    private static final int PASSWORD_LENGTH = 24;
    private static final int MIN_SPECIALS = 2;
    private static final int MAX_SPECIALS = 6;

    /**
     * MySQL refuses a user name longer than 32 characters (MariaDB allows 128), and an installation can
     * be pointed at either, so the tighter of the two is the one this core must satisfy. The whole name is
     * {@code u + id + _ + ten random}, so the id is clamped to what is left after the rest.
     */
    private static final int USERNAME_MAX_LENGTH = 32;

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private MySqlCredentials() {
    }

    static String usernameFor(String instanceId) {
        String id = instanceId == null ? "" : instanceId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("a database user belongs to a server");
        }
        int room = USERNAME_MAX_LENGTH - "u".length() - "_".length() - USERNAME_RANDOM_LENGTH;
        String clamped = id.length() <= room ? id : id.substring(0, room);
        return "u" + clamped + "_" + randomAlphanumeric(USERNAME_RANDOM_LENGTH);
    }

    static String newPassword() {
        char[] password = randomAlphanumeric(PASSWORD_LENGTH).toCharArray();
        int specials = MIN_SPECIALS + RANDOM.nextInt(MAX_SPECIALS - MIN_SPECIALS + 1);
        // Distinct positions, so "at least two specials" is true by construction and not by luck of the
        // draw: two replacements landing on one character would quietly leave a single special behind.
        int[] positions = shuffledPositions(PASSWORD_LENGTH);
        for (int i = 0; i < specials; i++) {
            password[positions[i]] = SPECIALS.charAt(RANDOM.nextInt(SPECIALS.length()));
        }
        return new String(password);
    }

    private static int[] shuffledPositions(int length) {
        int[] positions = new int[length];
        for (int i = 0; i < length; i++) {
            positions[i] = i;
        }
        for (int i = length - 1; i > 0; i--) {
            int j = RANDOM.nextInt(i + 1);
            int swap = positions[i];
            positions[i] = positions[j];
            positions[j] = swap;
        }
        return positions;
    }

    private static String randomAlphanumeric(int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(ALPHANUMERIC.charAt(RANDOM.nextInt(ALPHANUMERIC.length())));
        }
        return value.toString();
    }
}
