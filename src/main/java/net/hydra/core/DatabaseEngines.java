package net.hydra.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The kinds of database this core can hand a server, and which of them it can right now.
 *
 * <p>They differ in what they cost: MariaDB is a server the core keeps inside its own volume and fetches the first
 * time somebody needs it; MySQL is a host the operator runs somewhere else; SQLite is a file inside the server's
 * folder, with no server, no credentials and nothing to fetch. An operator picks one per database, and the panel
 * only offers the ones that can actually be created with this configuration - an engine that would fail is not a
 * choice, it is a trap.
 */
public final class DatabaseEngines {

    /** What serving a database actually involves. */
    public enum Kind {
        /** A server process that has to be reachable. */
        SERVER,
        /** A file the application opens itself. */
        FILE
    }

    public static final String MARIADB = "mariadb";
    public static final String MYSQL = "mysql";
    public static final String SQLITE = "sqlite";

    /** One engine, described for an operator rather than for the code. */
    public record Engine(String id, String name, Kind kind, boolean local, String note) {
    }

    private static final Engine MARIADB_ENGINE = new Engine(MARIADB, "MariaDB", Kind.SERVER, true,
            "runs inside this volume; fetched the first time it is needed, then kept");
    private static final Engine MYSQL_ENGINE = new Engine(MYSQL, "MySQL", Kind.SERVER, false,
            "the MySQL host configured for this panel");
    private static final Engine SQLITE_ENGINE = new Engine(SQLITE, "SQLite", Kind.FILE, false,
            "a file inside the server's own folder; no server, no download, no account");

    private static final List<Engine> ALL = List.of(MARIADB_ENGINE, MYSQL_ENGINE, SQLITE_ENGINE);

    private DatabaseEngines() {
    }

    /** Every engine this core understands, whether or not this configuration can offer it. */
    public static List<Engine> all() {
        return ALL;
    }

    public static Optional<Engine> byId(String id) {
        String wanted = id == null ? "" : id.trim().toLowerCase(java.util.Locale.ROOT);
        return ALL.stream().filter(engine -> engine.id().equals(wanted)).findFirst();
    }

    /**
     * The engines this configuration can actually create a database with.
     *
     * <p>Local mode offers MariaDB; a configured host offers MySQL; SQLite needs nothing at all, so it is always
     * there. That is also why SQLite alone is enough to make the Databases screen usable on a bare install.
     */
    public static List<Engine> available(CoreConfig.Database config) {
        List<Engine> engines = new ArrayList<>();
        if (config != null && config.isLocal()) {
            engines.add(MARIADB_ENGINE);
        }
        if (config != null && config.isConfigured() && !config.isLocal()) {
            engines.add(MYSQL_ENGINE);
        }
        engines.add(SQLITE_ENGINE);
        return engines;
    }

    /** The engine a database gets when the operator does not choose one. */
    public static String defaultFor(CoreConfig.Database config) {
        List<Engine> available = available(config);
        return available.isEmpty() ? SQLITE : available.get(0).id();
    }
}