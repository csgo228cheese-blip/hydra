package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The SQL this core sends to MySQL, and the credentials it mints, checked without a server.
 *
 * <p>The statements are a contract with upstream Pterodactyl - the panel's interface was built against
 * them - so they are asserted as exact text. The JDBC path is exercised against a recording connection
 * so that ordering, quoting and the {@code FLUSH} that follows a grant are covered too.
 */
class MySqlAdminTest {

    @Test
    void theCreateStatementsAreUpstreamsVerbatim() {
        assertEquals(List.of("CREATE DATABASE IF NOT EXISTS `s1_creative`"),
                MySqlAdmin.createDatabaseStatements("s1_creative"));
        assertEquals(List.of("CREATE USER `u1_abcdefghij`@`%` IDENTIFIED BY 'p@ss'"),
                MySqlAdmin.createUserStatements("u1_abcdefghij", "%", "p@ss"));
    }

    @Test
    void theGrantIsUpstreamsFullPrivilegeListThenAFlush() {
        assertEquals(List.of(
                "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER, REFERENCES, INDEX, LOCK TABLES, "
                        + "CREATE ROUTINE, ALTER ROUTINE, EXECUTE, CREATE TEMPORARY TABLES, CREATE VIEW, "
                        + "SHOW VIEW, EVENT, TRIGGER ON `s1_creative`.* TO `u1_abcdefghij`@`10.0.0.%`",
                "FLUSH PRIVILEGES"),
                MySqlAdmin.grantStatements("s1_creative", "u1_abcdefghij", "10.0.0.%"));
    }

    @Test
    void theRotateAndDropStatementsAreUpstreams() {
        assertEquals(List.of("ALTER USER `u1_abcdefghij`@`%` IDENTIFIED BY 'new-pw'"),
                MySqlAdmin.alterPasswordStatements("u1_abcdefghij", "%", "new-pw"));
        assertEquals(List.of("DROP DATABASE IF EXISTS `s1_creative`"),
                MySqlAdmin.dropDatabaseStatements("s1_creative"));
        assertEquals(List.of("DROP USER IF EXISTS `u1_abcdefghij`@`%`"),
                MySqlAdmin.dropUserStatements("u1_abcdefghij", "%"));
    }

    @Test
    void identifiersAndPasswordsAreQuotedNotConcatenated() {
        assertEquals("`we``ird`", MySqlAdmin.quoteIdentifier("we`ird"), "an embedded back-tick must be doubled");
        assertEquals("`%`", MySqlAdmin.quoteIdentifier("%"));
        assertEquals("'a\\'b\\\\c'", MySqlAdmin.quoteLiteral("a'b\\c"));
        assertEquals(List.of("CREATE USER `u`@`%` IDENTIFIED BY 'a\\'b'"),
                MySqlAdmin.createUserStatements("u", "%", "a'b"));
    }

    @Test
    void usernamesFitMysqlsThirtyTwoCharacterLimitAndStayUnique() {
        MySqlAdmin admin = MySqlAdmin.over(new Recording().connection);

        String shortId = admin.usernameFor("42");
        assertTrue(shortId.startsWith("u42_"), shortId);
        assertEquals("u42_".length() + 10, shortId.length());
        assertTrue(shortId.substring("u42_".length()).matches("[A-Za-z0-9]{10}"), shortId);

        String longest = admin.usernameFor("a".repeat(32));
        assertEquals(32, longest.length(), "MySQL refuses a user name longer than 32 characters");
        assertTrue(longest.startsWith("u" + "a".repeat(20) + "_"), longest);
        assertTrue(longest.substring(longest.length() - 10).matches("[A-Za-z0-9]{10}"), longest);

        assertNotEquals(admin.usernameFor("a".repeat(32)), admin.usernameFor("a".repeat(32)),
                "the ten random characters, not the id, carry the uniqueness");
    }

    @Test
    void passwordsAreTwentyFourCharactersCarryingTwoToSixSpecials() {
        MySqlAdmin admin = MySqlAdmin.over(new Recording().connection);

        for (int i = 0; i < 500; i++) {
            String password = admin.newPassword();
            assertEquals(24, password.length(), password);
            long specials = password.chars().filter(c -> "!@=.+^".indexOf(c) >= 0).count();
            long alphanumeric = password.chars().filter(Character::isLetterOrDigit).count();
            assertEquals(24, specials + alphanumeric, password);
            assertTrue(specials >= 2 && specials <= 6, "specials=" + specials + " in <" + password + ">");
        }
    }

    @Test
    void theJdbcFactoryRefusesTheLocalModeWhosePasswordItCannotOpen() {
        IOException failure = assertThrows(IOException.class,
                () -> MySqlAdmin.overJdbc(CoreConfig.Database.forLocal(3306)),
                "the local administrator password is sealed, so connecting from the configuration would use"
                        + " the ciphertext as a password");
        assertTrue(failure.getMessage().contains("LocalMariaDb"), failure.getMessage());
    }

    @Test
    void theJdbcImplementationRunsTheStatementsInOrder() throws Exception {
        Recording recording = new Recording();

        try (MySqlAdmin admin = MySqlAdmin.over(recording.connection)) {
            admin.createDatabase("s1_world");
            admin.createUser("u1_abcdefghij", "%", "pw");
            admin.grant("s1_world", "u1_abcdefghij", "%");
            admin.alterPassword("u1_abcdefghij", "%", "new");
            admin.dropUser("u1_abcdefghij", "%");
            admin.dropDatabase("s1_world");
            admin.ping();
        }

        assertEquals(List.of(
                "CREATE DATABASE IF NOT EXISTS `s1_world`",
                "CREATE USER `u1_abcdefghij`@`%` IDENTIFIED BY 'pw'",
                "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER, REFERENCES, INDEX, LOCK TABLES, "
                        + "CREATE ROUTINE, ALTER ROUTINE, EXECUTE, CREATE TEMPORARY TABLES, CREATE VIEW, "
                        + "SHOW VIEW, EVENT, TRIGGER ON `s1_world`.* TO `u1_abcdefghij`@`%`",
                "FLUSH PRIVILEGES",
                "ALTER USER `u1_abcdefghij`@`%` IDENTIFIED BY 'new'",
                "DROP USER IF EXISTS `u1_abcdefghij`@`%`",
                "DROP DATABASE IF EXISTS `s1_world`"),
                recording.statements);
        assertTrue(recording.pinged, "ping has to reach the connection");
        assertTrue(recording.closed, "close has to close the connection");
    }

    /** A JDBC connection that records every statement instead of talking to a server. */
    private static final class Recording {

        private final List<String> statements = new ArrayList<>();
        private boolean pinged;
        private boolean closed;
        private final Connection connection;

        Recording() {
            ClassLoader loader = MySqlAdminTest.class.getClassLoader();
            Statement statement = (Statement) Proxy.newProxyInstance(loader, new Class<?>[]{Statement.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "execute":
                                statements.add((String) args[0]);
                                return true;
                            case "close":
                                return null;
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
            connection = (Connection) Proxy.newProxyInstance(loader, new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "createStatement":
                                return statement;
                            case "isValid":
                                pinged = true;
                                return true;
                            case "close":
                                closed = true;
                                return null;
                            case "toString":
                                return "recording-connection";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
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
