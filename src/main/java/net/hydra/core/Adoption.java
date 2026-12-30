package net.hydra.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Takes over the servers a previous orchestrator left behind, without touching them.
 *
 * <p>The situation this exists for is concrete: a volume that already holds a folder of running
 * Minecraft servers - {@code servers/<name>/} - whose owner renames it to {@code instances/} and
 * starts this core instead. The core must see those servers, with the ports and memory they were
 * actually configured with, and it must not rewrite a single file to achieve that: a migration that
 * edits the thing it migrates is a migration the operator cannot undo by putting the old jar back.
 *
 * <p>So this class only reads. It reads the old {@code data/servers.json} when it is there, because
 * that is where the real memory limits and JVM arguments live, and it reads each server's own
 * {@code server.properties} and jar when it is not. Whatever it cannot know for certain is chosen
 * conservatively and said out loud in the report, never guessed silently.
 */
public final class Adoption {

    /** What a scan found, and what it decided not to take. */
    public record Report(List<Instance> adopted, List<String> notes) {

        public static Report empty() {
            return new Report(List.of(), List.of());
        }
    }

    /** One entry of the previous core's {@code data/servers.json}, as far as it is still readable. */
    record Legacy(String id, String name, String description, Integer port, Integer memoryMb, Integer cpus,
                  String javaVersion, String jarName, Boolean autostart, String jvmArgs, String appArgs,
                  Integer diskGb) {
    }

    /** Jar names that are unambiguously the program to start, in the order we prefer them. */
    private static final List<String> PREFERRED_JARS = List.of(
            "server.jar", "paper.jar", "purpur.jar", "folia.jar", "velocity.jar", "BungeeCord.jar",
            "fabric-server-launch.jar", "spigot.jar", "craftbukkit.jar", "minecraft_server.jar");

    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?.*");

    private static final int DEFAULT_MEMORY_MB = 2048;
    private static final int DEFAULT_CPUS = 2;
    private static final int MIN_PORT = 1024;
    private static final int FIRST_GAME_PORT = 25565;

    private Adoption() {
    }

    /**
     * Builds instance records for every folder under {@code instancesRoot} that no instance claims, and
     * under {@code legacyRoot} - the folder name the previous core used - when it is a different one.
     *
     * @param instancesRoot where servers live
     * @param legacyRoot    the previous core's folder of servers, or null
     * @param legacyFile    the previous core's definitions, or a path that does not exist
     * @param known         the instances already in the state file
     * @param config        the core's own configuration, for the memory ceiling and the panel port
     */
    public static Report scan(Path instancesRoot, Path legacyRoot, Path legacyFile, List<Instance> known,
                              CoreConfig config) throws IOException {
        Map<String, Legacy> legacy = readLegacy(legacyFile);
        Set<String> claimedDirectories = new HashSet<>();
        Set<String> knownDirectories = new HashSet<>();
        Set<String> takenIds = new HashSet<>();
        for (Instance instance : known) {
            claimedDirectories.add(instance.directory());
            knownDirectories.add(instance.directory());
            takenIds.add(instance.id());
        }
        Set<Integer> takenPorts = new HashSet<>();
        for (Instance instance : known) {
            takenPorts.add(instance.port());
            instance.allocations().forEach(extra -> takenPorts.add(extra.port()));
        }

        List<Path> directories = new ArrayList<>();
        directories.addAll(listServers(instancesRoot));
        if (legacyRoot != null && !legacyRoot.toAbsolutePath().normalize()
                .equals(instancesRoot.toAbsolutePath().normalize())) {
            directories.addAll(listServers(legacyRoot));
        }

        List<Instance> adopted = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        int notServers = 0;
        for (Path directory : directories) {
            String folder = directory.getFileName().toString();
            if (knownDirectories.contains(folder)) {
                // Already a server in the state file: nothing to say about it.
                continue;
            }
            if (claimedDirectories.contains(folder)) {
                notes.add("skipped " + relative(directory) + ": a folder with that name is already claimed");
                continue;
            }
            Legacy def = legacy.get(folder);
            Instance instance;
            try {
                instance = adopt(directory, folder, def, takenIds, takenPorts, config);
            } catch (RuntimeException e) {
                notes.add("skipped " + relative(directory) + ": " + e.getMessage());
                continue;
            }
            if (instance == null) {
                if (looksLikeAServer(directory)) {
                    notes.add("skipped " + relative(directory)
                            + ": no jar to start (or a Forge/NeoForge arguments file)");
                } else {
                    notServers++;
                }
                continue;
            }
            adopted.add(instance);
            claimedDirectories.add(folder);
            takenIds.add(instance.id());
            takenPorts.add(instance.port());
            String recorded = def == null || def.javaVersion() == null ? "" : def.javaVersion().trim();
            String javaNote = recorded.isEmpty() || recorded.equals(instance.javaVersion())
                    ? ""
                    : " (the record said Java " + recorded + ")";
            notes.add("adopted " + relative(directory) + " as <" + instance.id() + "> (" + instance.jar()
                    + ", port " + instance.port() + ", " + instance.memoryMb() + " MB, Java "
                    + instance.javaVersion() + javaNote + ")");
        }
        if (notServers > 0) {
            notes.add("ignored " + notServers + " folder" + (notServers == 1 ? "" : "s")
                    + " that hold no server folder (no server.properties, eula.txt, logs, world or ops.json)");
        }
        return new Report(List.copyOf(adopted), List.copyOf(notes));
    }

    private static List<Path> listServers(Path root) throws IOException {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(root)) {
            return entries.filter(Files::isDirectory)
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        }
    }

    /** The last two elements of a path, which is how the operator refers to a server folder. */
    private static String relative(Path directory) {
        Path parent = directory.getParent();
        return parent == null ? directory.getFileName().toString()
                : parent.getFileName() + "/" + directory.getFileName();
    }

    private static Instance adopt(Path directory, String folder, Legacy def, Set<String> takenIds,
                                  Set<Integer> takenPorts, CoreConfig config) throws IOException {
        String argsFile = findArgumentsFile(directory);
        String jar = preferredJar(directory, def, argsFile != null);
        if (jar == null && argsFile == null) {
            return null;
        }
        if (jar == null) {
            jar = "server.jar";
        }

        String minecraft = jar == null ? "" : minecraftVersion(directory.resolve(jar));
        String javaVersion = javaVersionOf(def, minecraft, jar == null ? null : directory.resolve(jar));
        int port = portOf(directory, def, takenPorts, config);
        int memory = memoryOf(def, config);
        int cpus = def != null && def.cpus() != null && def.cpus() >= 1 ? def.cpus() : DEFAULT_CPUS;

        String name = def != null && def.name() != null && !def.name().isBlank() ? def.name() : folder;
        String description = def != null && def.description() != null ? def.description() : "";
        String jvmArgs = def != null && def.jvmArgs() != null ? def.jvmArgs() : "";
        String appArgs = def != null && def.appArgs() != null ? def.appArgs() : "";
        boolean autostart = def != null && Boolean.TRUE.equals(def.autostart());

        // The previous core recorded a disk limit in gigabytes; an adopted server keeps it.
        int diskMb = def != null && def.diskGb() != null && def.diskGb() > 0 ? def.diskGb() * 1024 : 0;
        return new Instance(uniqueId(folder, takenIds), name, jar, javaVersion, memory, cpus, port, jvmArgs, appArgs,
                Instance.Role.SERVER, bindOf(directory), autostart, description,
                softwareOf(jar), minecraft, argsFile == null ? LaunchMode.JAR : LaunchMode.ARGS_FILE,
                argsFile == null ? "" : argsFile, folder, diskMb);
    }

    // ------------------------------------------------------------------ identity

    /** The folder name, made safe to use as an id, and made unique without renaming the folder. */
    static String uniqueId(String folder, Set<String> taken) {
        String base = slug(folder);
        if (!taken.contains(base)) {
            return base;
        }
        for (int suffix = 2; suffix < 1000; suffix++) {
            String candidate = base + "-" + suffix;
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no free id for <" + folder + ">");
    }

    static String slug(String folder) {
        StringBuilder slug = new StringBuilder(folder.length());
        for (int i = 0; i < folder.length(); i++) {
            char c = Character.toLowerCase(folder.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                slug.append(c);
            } else {
                slug.append('-');
            }
        }
        String trimmed = slug.toString().replaceAll("-{2,}", "-").replaceAll("^-+|-+$", "");
        if (trimmed.isEmpty()) {
            trimmed = "server";
        }
        char first = trimmed.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))) {
            trimmed = "s-" + trimmed;
        }
        return trimmed.length() > 32 ? trimmed.substring(0, 32).replaceAll("-+$", "") : trimmed;
    }

    // ------------------------------------------------------------------ files

    /** The jar this folder is started from, or null when there is none to start. */
    static String pickJar(Path directory, boolean argsFilePresent) throws IOException {
        return preferredJar(directory, null, argsFilePresent);
    }

    /**
     * The jar to start: the one the previous core recorded, when it is still there, because that is
     * the truth about how that server was run; otherwise the first of the names that can only be a
     * server, and finally the largest remaining jar.
     */
    static String preferredJar(Path directory, Legacy def, boolean argsFilePresent) throws IOException {
        if (def != null && def.jarName() != null && !def.jarName().isBlank()
                && Files.isRegularFile(directory.resolve(def.jarName().trim()))) {
            return def.jarName().trim();
        }
        for (String preferred : PREFERRED_JARS) {
            if (Files.isRegularFile(directory.resolve(preferred))) {
                return preferred;
            }
        }
        if (argsFilePresent) {
            return null;
        }
        if (!looksLikeAServer(directory)) {
            // A folder with a jar but none of the marks of a server folder is a piece of one - Paper's own
            // cache/, for instance - and adopting it would put a fake server on the dashboard.
            return null;
        }
        List<Path> candidates;
        try (Stream<Path> entries = Files.list(directory)) {
            candidates = entries.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .filter(path -> {
                        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                        return !name.contains("installer") && !name.contains("uninstall");
                    })
                    .sorted(Comparator.comparingLong(path -> {
                        try {
                            return -Files.size(path);
                        } catch (IOException e) {
                            return 0L;
                        }
                    }))
                    .toList();
        }
        return candidates.isEmpty() ? null : candidates.get(0).getFileName().toString();
    }

    /** The marks of a server folder: what a Minecraft server writes into its own directory. */
    static boolean looksLikeAServer(Path directory) {
        for (String mark : List.of("server.properties", "eula.txt", "ops.json", "banned-ips.json",
                "banned-players.json", "server-icon.png", "whitelist.json")) {
            if (Files.isRegularFile(directory.resolve(mark))) {
                return true;
            }
        }
        for (String folder : List.of("world", "logs", "plugins", "mods", "libraries")) {
            if (Files.isDirectory(directory.resolve(folder))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Forge and NeoForge start from a file their installer wrote, not from a jar with a main class.
     * Finding it is how an adopted Forge server stays startable.
     */
    static String findArgumentsFile(Path directory) throws IOException {
        List<String> preferred = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? List.of("win_args.txt", "unix_args.txt")
                : List.of("unix_args.txt", "win_args.txt");
        for (String name : preferred) {
            try (Stream<Path> files = Files.walk(directory, 12)) {
                Optional<Path> found = files.filter(Files::isRegularFile)
                        .filter(candidate -> name.equals(candidate.getFileName().toString()))
                        .findFirst();
                if (found.isPresent()) {
                    return directory.relativize(found.get()).toString().replace('\\', '/');
                }
            } catch (java.nio.file.NoSuchFileException e) {
                return null;
            }
        }
        return null;
    }

    /** The Minecraft version the jar declares, which is the only reliable way to know the JVM it needs. */
    static String minecraftVersion(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) {
            return "";
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("version.json");
            if (entry == null) {
                return "";
            }
            String raw;
            try (InputStream in = zip.getInputStream(entry)) {
                raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            JsonObject parsed = JsonParser.parseString(raw).getAsJsonObject();
            for (String field : List.of("id", "name")) {
                JsonElement value = parsed.get(field);
                if (value != null && !value.isJsonNull() && !value.getAsString().isBlank()) {
                    return value.getAsString().trim();
                }
            }
        } catch (IOException | RuntimeException e) {
            return "";
        }
        return "";
    }

    /** The Java a Minecraft version needs: 8 up to 1.16, 17 from 1.17, 21 from 1.20.5, 25 from 26.1. */
    public static String javaForMinecraft(String version) {
        if (version == null || version.isBlank()) {
            return "";
        }
        Matcher matcher = VERSION.matcher(version.trim());
        if (!matcher.matches()) {
            return "";
        }
        int major;
        int minor;
        int patch;
        try {
            major = Integer.parseInt(matcher.group(1));
            minor = Integer.parseInt(matcher.group(2));
            patch = matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3));
        } catch (NumberFormatException e) {
            return "";
        }
        if (major == 26 && minor >= 1) {
            return "25";
        }
        if (major != 1) {
            return "";
        }
        if (minor > 20 || (minor == 20 && patch >= 5)) {
            return "21";
        }
        if (minor >= 18) {
            return "17";
        }
        if (minor == 17) {
            return "17";
        }
        return "8";
    }

    /**
     * The Java version to start a server with.
     *
     * <p>What the previous orchestrator recorded usually wins, but never when the jar itself needs a newer
     * one: a record saying 17 for a jar whose classes are Java 21 produces a server that downloads, patches
     * and then dies with an unreadable class-version error a minute later. The higher of the two is the only
     * one that can work, so that is what is used. Both are then restricted to a version this core actually
     * provides - see {@link #provisionableJava}.
     */
    static String javaVersionOf(Legacy def, String minecraftVersion, Path jar) {
        String required = javaForMinecraft(minecraftVersion);
        if (required.isEmpty()) {
            required = javaForClassFiles(jar);
        }
        String recorded = def != null && def.javaVersion() != null && !def.javaVersion().isBlank()
                ? def.javaVersion().trim()
                : "";
        if (recorded.isEmpty()) {
            return provisionableJava(required.isEmpty() ? "21" : required);
        }
        return provisionableJava(higherJava(recorded, required));
    }

    /**
     * The nearest version this core can actually run a server on: the requested one, or the next one above
     * it, because a newer JVM runs older bytecode.
     *
     * <p>This substitution happens once, here, because a migration is the one place where it is a decision
     * the operator can read in the boot log. Nothing swaps a Java version at start time: a version this core
     * does not provide is refused where it enters (the startup screen, this report), with the list of what
     * it does provide.
     */
    static String provisionableJava(String wanted) {
        if (JavaRuntimes.isSupported(wanted)) {
            return wanted;
        }
        int requested;
        try {
            requested = Integer.parseInt(wanted == null ? "" : wanted.trim());
        } catch (NumberFormatException e) {
            return "21";
        }
        for (String supported : JavaRuntimes.SUPPORTED) {
            if (Integer.parseInt(supported) >= requested) {
                return supported;
            }
        }
        // Newer than anything we provision: kept as it is, so the start refuses by name instead of running
        // the server on something older than it asked for.
        return wanted;
    }

    /** The newer of two Java versions, numerically: 25 is above 21, and 8 below 17. */
    static String higherJava(String first, String second) {
        if (first == null || first.isBlank()) {
            return second == null ? "" : second;
        }
        if (second == null || second.isBlank()) {
            return first;
        }
        try {
            return Integer.parseInt(first.trim()) >= Integer.parseInt(second.trim()) ? first.trim() : second.trim();
        } catch (NumberFormatException e) {
            return first.trim();
        }
    }

    /** Reads one class file's major version; the fallback when a jar carries no version metadata. */
    static String javaForClassFiles(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) {
            return "";
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class") || name.startsWith("META-INF/")
                        || name.contains("/META-INF/")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] header = in.readNBytes(8);
                    if (header.length < 8 || header[0] != (byte) 0xCA || header[1] != (byte) 0xFE) {
                        continue;
                    }
                    int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
                    return javaForClassMajor(major);
                }
            }
        } catch (IOException | RuntimeException e) {
            return "";
        }
        return "";
    }

    static String javaForClassMajor(int major) {
        if (major <= 52) {
            return "8";
        }
        if (major <= 55) {
            return "11";
        }
        if (major <= 61) {
            return "17";
        }
        if (major <= 65) {
            return "21";
        }
        if (major == 66) {
            return "22";
        }
        if (major == 67) {
            return "23";
        }
        if (major == 68) {
            return "24";
        }
        return "25";
    }

    // ------------------------------------------------------------------ settings

    static int portOf(Path directory, Legacy def, Set<Integer> taken, CoreConfig config) throws IOException {
        Integer recorded = def == null ? null : def.port();
        Integer candidate = recorded != null && recorded >= 1 && recorded <= 65535
                ? recorded
                : configuredPort(directory);
        if (candidate != null && candidate >= 1 && candidate <= 65535
                && !taken.contains(candidate) && candidate != config.listenPort()) {
            return candidate;
        }
        if (candidate != null) {
            // The old configuration's port is unusable here - taken by another server or by the panel.
            // Walking upwards keeps the number in the same neighbourhood, which is easier to reason
            // about than a number from nowhere.
            for (int port = candidate; port <= 65535; port++) {
                if (!taken.contains(port) && port != config.listenPort()) {
                    return port;
                }
            }
        }
        for (int port = FIRST_GAME_PORT; port <= 65535; port++) {
            if (!taken.contains(port) && port != config.listenPort()) {
                return port;
            }
        }
        throw new IllegalStateException("no free port");
    }

    /** The port a server was configured with, from its own files. */
    static Integer configuredPort(Path directory) {
        try {
            Path properties = directory.resolve("server.properties");
            if (Files.isRegularFile(properties)) {
                ServerProperties parsed = ServerProperties.read(properties);
                Optional<String> value = parsed.get("server-port");
                if (value.isPresent() && !value.get().isBlank()) {
                    return Integer.parseInt(value.get().trim());
                }
            }
        } catch (IOException | RuntimeException e) {
            // fall through to the proxy's own configuration
        }
        try {
            Path velocity = directory.resolve("velocity.toml");
            if (Files.isRegularFile(velocity)) {
                for (String line : Files.readAllLines(velocity, StandardCharsets.UTF_8)) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("bind")) {
                        int colon = trimmed.lastIndexOf(':');
                        int quote = trimmed.lastIndexOf('"');
                        String port = trimmed.substring(colon + 1, quote > colon ? quote : trimmed.length()).trim();
                        return Integer.parseInt(port);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    /** Where the server actually listens, read from its own configuration rather than assumed. */
    static Instance.Bind bindOf(Path directory) {
        try {
            Path properties = directory.resolve("server.properties");
            if (!Files.isRegularFile(properties)) {
                return Instance.Bind.ALL;
            }
            Optional<String> value = ServerProperties.read(properties).get("server-ip");
            if (value.isEmpty() || value.get().isBlank()) {
                return Instance.Bind.ALL;
            }
            String address = value.get().trim();
            return address.equals("127.0.0.1") || address.equalsIgnoreCase("localhost") || address.equals("::1")
                    ? Instance.Bind.LOOPBACK
                    : Instance.Bind.ALL;
        } catch (IOException e) {
            return Instance.Bind.ALL;
        }
    }

    static int memoryOf(Legacy def, CoreConfig config) {
        if (def != null && def.memoryMb() != null && def.memoryMb() >= 128) {
            return def.memoryMb();
        }
        int ceiling = config.memoryLimitMb();
        if (ceiling <= 0) {
            return DEFAULT_MEMORY_MB;
        }
        return Math.max(512, Math.min(DEFAULT_MEMORY_MB, ceiling / 2));
    }

    static String softwareOf(String jar) {
        String name = jar == null ? "" : jar.toLowerCase(Locale.ROOT);
        if (name.contains("purpur")) {
            return "purpur";
        }
        if (name.contains("folia")) {
            return "folia";
        }
        if (name.contains("paper")) {
            return "paper";
        }
        if (name.contains("velocity")) {
            return "velocity";
        }
        if (name.contains("bungeecord")) {
            return "bungeecord";
        }
        if (name.contains("neoforge")) {
            return "neoforge";
        }
        if (name.contains("forge")) {
            return "forge";
        }
        if (name.contains("fabric")) {
            return "fabric";
        }
        return "vanilla";
    }

    // ------------------------------------------------------------------ the previous core

    /**
     * Reads {@code data/servers.json} if it exists. The previous core wrote a bare JSON array of
     * definitions; a {@code {"servers": […]}} wrapper is accepted too, because being strict about a
     * file we are only reading would turn a migration into a puzzle.
     */
    static Map<String, Legacy> readLegacy(Path file) {
        Map<String, Legacy> definitions = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) {
            return definitions;
        }
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            JsonArray array = null;
            if (parsed.isJsonArray()) {
                array = parsed.getAsJsonArray();
            } else if (parsed.isJsonObject()) {
                JsonElement servers = parsed.getAsJsonObject().get("servers");
                if (servers != null && servers.isJsonArray()) {
                    array = servers.getAsJsonArray();
                }
            }
            if (array == null) {
                return definitions;
            }
            for (JsonElement entry : array) {
                if (!entry.isJsonObject()) {
                    continue;
                }
                Legacy legacy = toLegacy(entry.getAsJsonObject());
                if (legacy != null && legacy.id() != null && !legacy.id().isBlank()) {
                    definitions.put(legacy.id(), legacy);
                }
            }
        } catch (IOException | RuntimeException e) {
            return definitions;
        }
        return definitions;
    }

    private static Legacy toLegacy(JsonObject entry) {
        return new Legacy(
                string(entry, "id"),
                string(entry, "name"),
                string(entry, "description"),
                integer(entry, "port"),
                integer(entry, "memoryMb"),
                integer(entry, "cpus"),
                string(entry, "javaVersion"),
                string(entry, "jarName"),
                bool(entry, "autostart"),
                string(entry, "jvmArgs"),
                string(entry, "appArgs"),
                integer(entry, "diskGb"));
    }

    private static String string(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static Integer integer(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        try {
            return value.getAsInt();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Boolean bool(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        try {
            return value.getAsBoolean();
        } catch (RuntimeException e) {
            return null;
        }
    }
}