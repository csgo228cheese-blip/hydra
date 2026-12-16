package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Which database engines a configuration can actually hand out.
 *
 * <p>An engine that would fail is not a choice. Local mode can offer MariaDB because the core brings it up itself;
 * a configured host can offer MySQL; SQLite needs nothing, so it is always there - which is also what makes the
 * Databases screen usable on an install that has configured no database at all.
 */
class DatabaseEnginesTest {

    private static List<String> ids(CoreConfig.Database config) {
        return DatabaseEngines.available(config).stream().map(DatabaseEngines.Engine::id).toList();
    }

    @Test
    void localModeOffersMariaDbAndSqlite() {
        assertEquals(List.of(DatabaseEngines.MARIADB, DatabaseEngines.SQLITE),
                ids(CoreConfig.Database.forLocal(3306)));
    }

    @Test
    void aConfiguredHostOffersMySqlAndSqlite() {
        CoreConfig.Database external = new CoreConfig.Database("db.example.com", 3306, "hydra", "a password",
                3, "", 3306, "external", 3306);

        assertEquals(List.of(DatabaseEngines.MYSQL, DatabaseEngines.SQLITE), ids(external));
    }

    @Test
    void anInstallThatConfiguredNothingStillOffersSqlite() {
        assertEquals(List.of(DatabaseEngines.SQLITE), ids(CoreConfig.Database.DISABLED));
    }

    @Test
    void theDefaultFollowsWhatIsConfigured() {
        assertEquals(DatabaseEngines.MARIADB, DatabaseEngines.defaultFor(CoreConfig.Database.forLocal(3306)));
        assertEquals(DatabaseEngines.SQLITE, DatabaseEngines.defaultFor(CoreConfig.Database.DISABLED));
    }

    @Test
    void anEngineIsLookedUpByItsIdWhateverTheCase() {
        assertTrue(DatabaseEngines.byId("SQLITE").isPresent());
        assertTrue(DatabaseEngines.byId(" sqlite ").isPresent());
        assertTrue(DatabaseEngines.byId("postgres").isEmpty(), "an engine that is not there is not offered");
        assertTrue(DatabaseEngines.byId(null).isEmpty());
    }

    @Test
    void aDatabaseWrittenBeforeEnginesExistedReadsAsMySql() {
        Database old = new Database("db1", "survival", "s1_world", "s1", "secret", "%", "db.example.com", 3306,
                1_700_000_000_000L, null);

        assertEquals(DatabaseEngines.MYSQL, old.engineId(), "MySQL is what all of them were");
        assertEquals(DatabaseEngines.MYSQL, new Database("db1", "survival", "s1_world", "s1", "secret", "%",
                "db.example.com", 3306, 1L, "").engineId());
    }
}