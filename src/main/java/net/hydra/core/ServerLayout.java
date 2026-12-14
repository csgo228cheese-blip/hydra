package net.hydra.core;

import java.util.Locale;

/**
 * Where a downloaded plugin, mod or datapack belongs inside a server.
 *
 * <p>A Paper server with a jar in {@code mods/} ignores it; a Fabric server with a jar in
 * {@code plugins/} does the same. The directory is therefore decided by the server's own software, not by
 * whatever the operator typed into the search box.
 */
public final class ServerLayout {

    private ServerLayout() {
    }

    /** The directory a plugin or mod goes in, for the software this server runs. */
    public static String contentDirectory(String software) {
        String loader = software == null ? "" : software.trim().toLowerCase(Locale.ROOT);
        return switch (loader) {
            case "fabric", "forge", "neoforge", "quilt" -> "mods";
            case "paper", "purpur", "folia", "spigot", "bukkit", "velocity", "waterfall", "bungeecord" -> "plugins";
            default -> "plugins";
        };
    }

    /** Datapacks live in the world, and there is one world per server. */
    public static String datapackDirectory() {
        return "world/datapacks";
    }

    /** True when a path is one of the directories this class hands out, so a caller can refuse anything else. */
    public static boolean isContentDirectory(String path) {
        return "plugins".equals(path) || "mods".equals(path) || datapackDirectory().equals(path);
    }

    /** The folder name to show the operator: "mods" for a modded server, "plugins" otherwise. */
    public static String describe(String software) {
        return contentDirectory(software);
    }
}