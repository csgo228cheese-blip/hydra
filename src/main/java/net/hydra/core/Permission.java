package net.hydra.core;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * What a person is allowed to do on one server.
 *
 * <p>Deliberately flat: no permission implies another. Someone trusted with the console is not
 * thereby trusted to delete files, and someone who may restart a server is not thereby allowed to
 * read its log. Every grant is explicit, so "why can this person do that" always has one answer.
 */
public enum Permission {

    /** Read the console and the recent log. */
    CONSOLE_READ,
    /** Send a command to the server. */
    CONSOLE_WRITE,
    /** Start, stop, restart, kill. */
    POWER,
    /** Browse, read and download files. */
    FILES_READ,
    /** Upload, edit, rename, delete files. */
    FILES_WRITE,
    /** Change memory, CPU, jar, Java version, JVM and application arguments. */
    STARTUP,
    /** Create, restore and delete backups. */
    BACKUPS,
    /** Create, rotate and delete the MySQL databases this server may use. */
    DATABASES,
    /** Assign, annotate, promote and release the ports this server may use. */
    ALLOCATIONS,
    /** Create and edit scheduled tasks. */
    SCHEDULES,
    /** Grant or revoke other people's access to this server. */
    USERS,
    /** Read the server's activity log. */
    ACTIVITY;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<Permission> fromWire(String value) {
        if (value == null) {
            return Optional.empty();
        }
        for (Permission permission : values()) {
            if (permission.wire().equals(value.trim().toLowerCase(Locale.ROOT))) {
                return Optional.of(permission);
            }
        }
        return Optional.empty();
    }

    /**
     * Parses a set of wire names, ignoring the ones we do not know. An unknown name must cost the
     * entry its unknown bit, not the whole grant.
     */
    public static Set<Permission> parseAll(Collection<String> values) {
        Set<Permission> parsed = new LinkedHashSet<>();
        if (values == null) {
            return Set.of();
        }
        for (String value : values) {
            fromWire(value).ifPresent(parsed::add);
        }
        return Set.copyOf(parsed);
    }
}