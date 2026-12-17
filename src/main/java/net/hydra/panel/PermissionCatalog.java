package net.hydra.panel;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import net.hydra.core.Permission;

/**
 * Translation between the panel's permission vocabulary and ours.
 *
 * <p>The interface renders its subuser dialog from the catalogue served at
 * {@code /api/client/permissions}: the groups we do not list simply do not appear. That is how the
 * screens we cannot honour - SFTP, for one - stay out of the interface without patching the
 * interface's code.
 *
 * <p>Our model is deliberately coarser (ten permissions rather than forty keys). The mapping is
 * lossy in one direction on purpose: "start", "stop" and "restart" are one decision for us, and
 * someone granted that can do all three.
 */
public final class PermissionCatalog {

    private static final Map<String, Group> GROUPS = buildGroups();

    private PermissionCatalog() {
    }

    private record Group(String description, Map<String, String> keys) {
    }

    /** The catalogue in the exact shape the interface's permission dialog expects. */
    public static JsonObject asJson() {
        JsonObject groups = new JsonObject();
        for (Map.Entry<String, Group> entry : GROUPS.entrySet()) {
            JsonObject group = new JsonObject();
            group.addProperty("description", entry.getValue().description());
            JsonObject keys = new JsonObject();
            entry.getValue().keys().forEach(keys::addProperty);
            group.add("keys", keys);
            groups.add(entry.getKey(), group);
        }
        return groups;
    }

    /** The panel's permission strings for one of our permissions. */
    public static Set<String> toPanel(Permission permission) {
        return switch (permission) {
            case CONSOLE_READ -> Set.of("websocket.connect");
            case CONSOLE_WRITE -> Set.of("control.console");
            case POWER -> Set.of("control.start", "control.stop", "control.restart");
            case FILES_READ -> Set.of("file.read", "file.read-content");
            case FILES_WRITE -> Set.of("file.create", "file.update", "file.delete", "file.archive");
            case STARTUP -> Set.of("startup.read", "startup.update");
            case BACKUPS -> Set.of("backup.create", "backup.read", "backup.download", "backup.delete",
                    "backup.restore");
            case DATABASES -> Set.of("database.create", "database.read", "database.update", "database.delete",
                    "database.view_password");
            case ALLOCATIONS -> Set.of("allocation.read", "allocation.create", "allocation.update",
                    "allocation.delete");
            case SCHEDULES -> Set.of("schedule.create", "schedule.read", "schedule.update", "schedule.delete");
            case USERS -> Set.of("user.create", "user.read", "user.update", "user.delete");
            case ACTIVITY -> Set.of("activity.read");
        };
    }

    public static Set<String> toPanel(Set<Permission> permissions) {
        Set<String> translated = new LinkedHashSet<>();
        for (Permission permission : permissions) {
            translated.addAll(toPanel(permission));
        }
        return translated;
    }

    /**
     * The reverse mapping, used when the dialog sends a set of the panel's permission strings back.
     *
     * <p>Values the interface sends that we do not implement are dropped rather than promoted into
     * something coarser: granting "databases" must not silently grant file access.
     */
    public static Set<Permission> fromPanel(Iterable<String> keys) {
        Set<Permission> permissions = new LinkedHashSet<>();
        if (keys == null) {
            return permissions;
        }
        for (String key : keys) {
            String clean = key == null ? "" : key.trim().toLowerCase(java.util.Locale.ROOT);
            if (clean.equals("websocket.connect")) {
                permissions.add(Permission.CONSOLE_READ);
            } else if (clean.equals("control.console")) {
                permissions.add(Permission.CONSOLE_WRITE);
            } else if (clean.startsWith("control.")) {
                permissions.add(Permission.POWER);
            } else if (clean.startsWith("file.")) {
                permissions.add(clean.equals("file.read") || clean.equals("file.read-content")
                        ? Permission.FILES_READ : Permission.FILES_WRITE);
            } else if (clean.startsWith("backup.")) {
                permissions.add(Permission.BACKUPS);
            } else if (clean.startsWith("database.")) {
                permissions.add(Permission.DATABASES);
            } else if (clean.startsWith("allocation.")) {
                permissions.add(Permission.ALLOCATIONS);
            } else if (clean.startsWith("schedule.")) {
                permissions.add(Permission.SCHEDULES);
            } else if (clean.startsWith("startup.")) {
                permissions.add(Permission.STARTUP);
            } else if (clean.startsWith("user.")) {
                permissions.add(Permission.USERS);
            } else if (clean.startsWith("activity.")) {
                permissions.add(Permission.ACTIVITY);
            }
        }
        return permissions;
    }

    private static Map<String, Group> buildGroups() {
        Map<String, Group> groups = new LinkedHashMap<>();
        groups.put("websocket", new Group(
                "Allows the user to connect to the server websocket, giving them access to view console output"
                        + " and realtime server stats.",
                Map.of("connect", "Allows a user to connect to the websocket instance for a server to stream"
                        + " the console.")));
        groups.put("control", new Group(
                "Permissions that control a user's ability to control the power state of a server, or send"
                        + " commands.",
                Map.of("console", "Allows a user to send commands to the server instance via the console.",
                        "start", "Allows a user to start the server if it is stopped.",
                        "stop", "Allows a user to stop a server if it is running.",
                        "restart", "Allows a user to perform a server restart. This allows them to start the"
                                + " server if it is offline, but not put the server in a completely stopped"
                                + " state.")));
        groups.put("user", new Group(
                "Permissions that allow a user to manage other subusers on a server. They will never be able to"
                        + " edit their own account, or assign permissions they do not have themselves.",
                Map.of("create", "Allows a user to create new subusers for the server.",
                        "read", "Allows the user to view subusers and their permissions for the server.",
                        "update", "Allows a user to modify other subusers.",
                        "delete", "Allows a user to delete a subuser from the server.")));
        groups.put("file", new Group(
                "Permissions that control a user's ability to modify the filesystem for this server.",
                Map.of("create", "Allows a user to create additional files and folders via the Panel or direct"
                                + " upload.",
                        "read", "Allows a user to view the contents of a directory, but not view the contents of"
                                + " or download files.",
                        "read-content", "Allows a user to view the contents of a given file. This will also allow"
                                + " the user to download files.",
                        "update", "Allows a user to update the contents of an existing file or directory.",
                        "delete", "Allows a user to delete files or directories.",
                        "archive", "Allows a user to archive the contents of a directory as well as decompress"
                                + " existing archives on the system.")));
        groups.put("backup", new Group(
                "Permissions that control a user's ability to generate and manage server backups.",
                Map.of("create", "Allows a user to create new backups for this server.",
                        "read", "Allows a user to view all backups that exist for this server.",
                        "delete", "Allows a user to remove backups from the system.",
                        "download", "Allows a user to download a backup for the server. Danger: this allows a"
                                + " user to access all files for the server in the backup.",
                        "restore", "Allows a user to restore a backup for the server. Danger: this allows the"
                                + " user to delete all of the server files in the process.")));
        groups.put("database", new Group(
                "Permissions that control a user's access to the database management for this server.",
                Map.of("create", "Allows a user to create a new database for this server.",
                        "read", "Allows a user to view the database associated with this server.",
                        "update", "Allows a user to rotate the password on a database instance. If the user does"
                                + " not have the view_password permission they will not see the updated password.",
                        "delete", "Allows a user to remove a database instance from this server.",
                        "view_password", "Allows a user to view the password associated with a database instance"
                                + " for this server.")));
        groups.put("allocation", new Group(
                "Permissions that control a user's access to the server's ports: which ones it may use, what they"
                        + " are for, and which one faces the world.",
                java.util.Map.of(
                        "read", "Allows access to the server allocation management pages.",
                        "create", "Allows a user to assign another of the container's ports to this server.",
                        "update", "Allows user permission to make modifications to the server's allocations.",
                        "delete", "Allows a user to release one of this server's extra ports.")));
        groups.put("startup", new Group(
                "Permissions that control a user's ability to view this server's startup parameters.",
                Map.of("read", "Allows a user to view the startup variables for a server.",
                        "update", "Allows a user to modify the startup variables for the server.")));
        groups.put("schedule", new Group(
                "Permissions that control a user's access to the schedule management for this server.",
                Map.of("create", "Allows a user to create new schedules for this server.",
                        "read", "Allows a user to view schedules and the tasks associated with them for this"
                                + " server.",
                        "update", "Allows a user to update schedules and schedule tasks for this server.",
                        "delete", "Allows a user to delete schedules for this server.")));
        groups.put("activity", new Group(
                "Permissions that control a user's access to the server activity logs.",
                Map.of("read", "Allows a user to view the activity logs for the server.")));
        return java.util.Collections.unmodifiableMap(groups);
    }
}
