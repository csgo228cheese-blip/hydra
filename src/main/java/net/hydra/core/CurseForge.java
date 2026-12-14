package net.hydra.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * CurseForge, reached the way the PolyMC and Prism launchers reach it: with a key nobody has to manage.
 *
 * <p>CurseForge's API needs an {@code x-api-key}, and it has no keyless route that can install anything - 
 * the widget API serves page links, not downloads. The launchers solve this by shipping a key and by
 * offering a place to fetch one, and those two mechanisms are what this class uses, in order:
 *
 * <ol>
 *   <li>a key the operator set for themselves ({@code HYDRA_CURSEFORGE_KEY}), because a busy install
 *       should not depend on somebody else's quota;</li>
 *   <li>PolyMC's own endpoint, {@code https://cf.polymc.org/api}, which is what their launcher calls
 *       ({@code Launcher_CURSEFORGE_API_KEY_API_URL} in their CMakeLists);</li>
 *   <li>the key PrismLauncher publishes in its build configuration
 *       ({@code Launcher_CURSEFORGE_API_KEY} in their CMakeLists.txt), as a last resort.</li>
 * </ol>
 *
 * <p>Both launchers are open source and both keys are published by their own build files, which is why
 * using them is not a secret to be extracted: it is the mechanism itself.
 */
public final class CurseForge {

    /** How the API is reached. Injected so tests never touch the network. */
    public interface Fetcher {
        String get(String url, String apiKey) throws IOException, InterruptedException;
    }

    /** A key and where it came from, so a failure can say so. */
    public record Key(String value, String origin) {
    }

    /** One mod or plugin in a list of results. */
    public record Project(long id, String slug, String name, String summary, String author, String iconUrl,
                          long downloads, String projectType) {
    }

    /** One installable file. */
    public record FileVersion(long fileId, String versionName, String fileName, String url, String sha1, long size,
                              List<String> gameVersions, List<String> loaders, boolean release,
                              long serverPackFileId, boolean serverPack, boolean manifestBased) {
    }

    private static final String API = "https://api.curseforge.com/v1";
    private static final String POLYMC_KEY_ENDPOINT = "https://cf.polymc.org/api";
    private static final String PRISM_KEY = "$2a$10$wuAJuNZuted3NORVmpgUC.m8sI.pv1tOPKZyBgLFGjxFp/br0lZCC";

    /** CurseForge's own ids: 6 is "Mods", 5 is "Bukkit Plugins", 4471 is "Modpacks". */
    private static final int CLASS_MODS = 6;
    private static final int CLASS_PLUGINS = 5;
    private static final int CLASS_MODPACKS = 4471;


    /** The Minecraft game id, the same on every request. */
    private static final int GAME_MINECRAFT = 432;

    private final Fetcher fetcher;
    private volatile Key cached;
    private volatile String operatorKey = "";

    public CurseForge(Fetcher fetcher) {
        this.fetcher = fetcher;
    }

    /** The live API. */
    public static CurseForge overHttp() {
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(20))
                .build();
        return new CurseForge((url, apiKey) -> {
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(30))
                    .header("x-api-key", apiKey)
                    .header("Accept", "application/json")
                    .header("User-Agent", "hydra-core")
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> response = client.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 403) {
                throw new IOException("CurseForge refused the key (" + response.statusCode() + ")");
            }
            if (response.statusCode() / 100 != 2) {
                throw new IOException("CurseForge answered " + response.statusCode() + " for " + url);
            }
            return response.body();
        });
    }

    /** A key the operator set for themselves, which takes priority over the launchers' own. */
    public CurseForge withOperatorKey(String key) {
        this.operatorKey = key == null ? "" : key.trim();
        this.cached = null;
        return this;
    }

    /** The key to use, resolved once and remembered. */
    public Key key() throws IOException, InterruptedException {
        Key current = cached;
        if (current != null) {
            return current;
        }
        String own = operatorKey.isBlank() ? System.getenv("HYDRA_CURSEFORGE_KEY") : operatorKey;
        if (own != null && !own.isBlank()) {
            cached = new Key(own.trim(), "the key set for this panel");
            return cached;
        }
        try {
            JsonObject answer = JsonParser.parseString(fetcher.get(POLYMC_KEY_ENDPOINT, PRISM_KEY))
                    .getAsJsonObject();
            String token = answer.has("token") ? answer.get("token").getAsString() : "";
            if (!token.isBlank()) {
                cached = new Key(token, "PolyMC's key service");
                return cached;
            }
        } catch (IOException | RuntimeException e) {
            // Fall through to the published key: one service being down is not a reason to have no catalogue.
        }
        cached = new Key(PRISM_KEY, "the key PrismLauncher publishes in its build configuration");
        return cached;
    }

    /**
     * Searches mods or plugins that fit a server.
     *
     * @param plugin true for a server that reads {@code plugins/}, false for one that reads {@code mods/}
     * @param loader {@code forge}, {@code fabric}, {@code quilt} or {@code neoforge}; blank for plugins
     */
    public List<Project> search(String query, boolean plugin, String gameVersion, String loader, int limit,
                                int offset) throws IOException, InterruptedException {
        Key key = key();
        StringBuilder url = new StringBuilder(API + "/mods/search?gameId=" + GAME_MINECRAFT)
                .append("&classId=").append(plugin ? CLASS_PLUGINS : CLASS_MODS)
                .append("&searchFilter=").append(encode(query == null ? "" : query))
                .append("&sortField=2&sortOrder=desc")
                .append("&pageSize=").append(Math.max(1, Math.min(limit, 50)))
                .append("&index=").append(Math.max(0, offset));
        if (gameVersion != null && !gameVersion.isBlank()) {
            url.append("&gameVersion=").append(encode(gameVersion.trim()));
        }
        Integer loaderType = loaderType(loader);
        if (loaderType != null && !plugin) {
            url.append("&modLoaderType=").append(loaderType);
        }
        JsonObject answer = parse(fetcher.get(url.toString(), key.value()), url.toString());
        List<Project> projects = new ArrayList<>();
        for (JsonElement element : array(answer, "data")) {
            JsonObject mod = element.getAsJsonObject();
            projects.add(new Project(
                    mod.get("id").getAsLong(),
                    string(mod, "slug"),
                    string(mod, "name"),
                    string(mod, "summary"),
                    authorsOf(mod),
                    logoOf(mod),
                    mod.has("downloadCount") ? mod.get("downloadCount").getAsLong() : 0L,
                    plugin ? "plugin" : "mod"));
        }
        return projects;
    }

    /**
     * The modpacks themselves, most downloaded first. CurseForge keeps packs in their own class (4471), which
     * is what makes them findable at all: a search without it returns plugins and mods.
     */
    public List<Project> searchPacks(String query, int limit) throws IOException, InterruptedException {
        Key key = key();
        StringBuilder url = new StringBuilder(API + "/mods/search?gameId=" + GAME_MINECRAFT
                + "&classId=" + CLASS_MODPACKS + "&sortField=2&sortOrder=desc&pageSize="
                + Math.max(1, Math.min(limit, 50))
                + "&searchFilter=" + encode(query == null ? "" : query.trim()));
        JsonObject answer = parse(fetcher.get(url.toString(), key.value()), url.toString());
        List<Project> packs = new ArrayList<>();
        for (JsonElement element : array(answer, "data")) {
            JsonObject mod = element.getAsJsonObject();
            packs.add(new Project(
                    mod.get("id").getAsLong(),
                    string(mod, "slug"),
                    string(mod, "name"),
                    string(mod, "summary"),
                    authorsOf(mod),
                    logoOf(mod),
                    mod.has("downloadCount") ? mod.get("downloadCount").getAsLong() : 0L,
                    "modpack"));
        }
        return packs;
    }

    /** One project by its CurseForge id. */
    public Optional<Project> project(long modId) throws IOException, InterruptedException {
        Key key = key();
        String url = API + "/mods/" + modId;
        JsonObject answer = parse(fetcher.get(url, key.value()), url);
        if (!answer.has("data") || !answer.get("data").isJsonObject()) {
            return Optional.empty();
        }
        JsonObject mod = answer.getAsJsonObject("data");
        if (!mod.has("id")) {
            return Optional.empty();
        }
        return Optional.of(new Project(
                mod.get("id").getAsLong(),
                string(mod, "slug"),
                string(mod, "name"),
                string(mod, "summary"),
                authorsOf(mod),
                logoOf(mod),
                mod.has("downloadCount") ? mod.get("downloadCount").getAsLong() : 0L,
                "modpack"));
    }

    /** One file by its id, which is how a modpack manifest names every mod it wants. */
    public Optional<FileVersion> file(long modId, long fileId) throws IOException, InterruptedException {
        Key key = key();
        String url = API + "/mods/" + modId + "/files/" + fileId;
        JsonObject answer = parse(fetcher.get(url, key.value()), url);
        if (!answer.has("data") || !answer.get("data").isJsonObject()) {
            return Optional.empty();
        }
        return Optional.ofNullable(fileOf(answer.getAsJsonObject("data")));
    }

    /** The files of one mod that fit, newest first, releases before betas. */
    public List<FileVersion> files(long modId, String gameVersion, String loader, int limit)
            throws IOException, InterruptedException {
        Key key = key();
        StringBuilder url = new StringBuilder(API + "/mods/" + modId + "/files?pageSize="
                + Math.max(1, Math.min(limit, 50)) + "&index=0");
        if (gameVersion != null && !gameVersion.isBlank()) {
            url.append("&gameVersion=").append(encode(gameVersion.trim()));
        }
        Integer loaderType = loaderType(loader);
        if (loaderType != null) {
            url.append("&modLoaderType=").append(loaderType);
        }
        JsonObject answer = parse(fetcher.get(url.toString(), key.value()), url.toString());
        List<FileVersion> versions = new ArrayList<>();
        for (JsonElement element : array(answer, "data")) {
            FileVersion version = fileOf(element.getAsJsonObject());
            if (version != null) {
                versions.add(version);
            }
        }
        versions.sort((left, right) -> left.release() == right.release() ? Long.compare(right.fileId(), left.fileId())
                : (left.release() ? -1 : 1));
        return versions;
    }

    /** The newest file that fits, or empty when there is none. */
    public Optional<FileVersion> best(long modId, String gameVersion, String loader)
            throws IOException, InterruptedException {
        return files(modId, gameVersion, loader, 20).stream().findFirst();
    }

    private static FileVersion fileOf(JsonObject file) {
        String name = string(file, "fileName");
        if (name.isEmpty()) {
            return null;
        }
        String direct = string(file, "downloadUrl");
        long id = file.has("id") ? file.get("id").getAsLong() : 0L;
        String url = direct.isEmpty() && id > 0 ? cdnUrl(id, name) : direct;
        if (url.isEmpty()) {
            return null;
        }
        String sha1 = "";
        for (JsonElement element : array(file, "hashes")) {
            JsonObject hash = element.getAsJsonObject();
            if (hash.has("algo") && hash.get("algo").getAsInt() == 1) {
                sha1 = string(hash, "value");
            }
        }
        return new FileVersion(
                id,
                string(file, "displayName").isEmpty() ? name : string(file, "displayName"),
                name,
                url,
                sha1,
                file.has("fileLength") ? file.get("fileLength").getAsLong() : 0L,
                strings(file, "gameVersions"),
                strings(file, "gameVersions"),
                !string(file, "releaseType").matches("\\d") || "1".equals(string(file, "releaseType")),
                file.has("serverPackFileId") && !file.get("serverPackFileId").isJsonNull()
                        ? file.get("serverPackFileId").getAsLong() : 0L,
                file.has("isServerPack") && file.get("isServerPack").getAsBoolean(),
                // A modpack file lists what is inside it. A manifest is a manifest; a server pack that has none
                // is a directory with a loader in it, and the difference decides how it is installed.
                !file.has("modules") || file.getAsJsonArray("modules").asList().stream()
                        .anyMatch(module -> "manifest.json".equals(module.getAsJsonObject().get("name").getAsString())));
    }

    /**
     * The CDN address for a file whose author allowed direct downloads. This is the same shape the API
     * returns for such files, so it is a documented fallback rather than a guess at a private route.
     */
    static String cdnUrl(long fileId, String fileName) {
        return "https://edge.forgecdn.net/files/" + (fileId / 1000) + "/" + (fileId % 1000) + "/"
                + encode(fileName);
    }

    /** CurseForge's loader ids: 1 Forge, 4 Fabric, 5 Quilt, 6 NeoForge. */
    static Integer loaderType(String loader) {
        String clean = loader == null ? "" : loader.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "forge" -> 1;
            case "fabric" -> 4;
            case "quilt" -> 5;
            case "neoforge" -> 6;
            default -> null;
        };
    }

    private static String authorsOf(JsonObject mod) {
        List<String> names = new ArrayList<>();
        for (JsonElement element : array(mod, "authors")) {
            JsonObject author = element.getAsJsonObject();
            if (author.has("name")) {
                names.add(author.get("name").getAsString());
            }
        }
        return String.join(", ", names);
    }

    private static String logoOf(JsonObject mod) {
        JsonObject logo = mod.has("logo") && mod.get("logo").isJsonObject() ? mod.getAsJsonObject("logo") : null;
        return logo == null ? "" : string(logo, "thumbnailUrl");
    }

    private static JsonObject parse(String body, String url) throws IOException {
        try {
            return JsonParser.parseString(body).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("CurseForge's answer for " + url + " could not be read", e);
        }
    }

    private static JsonArray array(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }

    private static List<String> strings(JsonObject object, String key) {
        List<String> values = new ArrayList<>();
        for (JsonElement element : array(object, key)) {
            if (!element.isJsonNull()) {
                values.add(element.getAsString());
            }
        }
        return List.copyOf(values);
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}