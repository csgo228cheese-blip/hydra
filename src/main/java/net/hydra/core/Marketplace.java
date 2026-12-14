package net.hydra.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The plugin and mod catalogue: Modrinth, which needs no API key and publishes everything we need to
 * install a file honestly (a direct URL and a checksum).
 *
 * <p>CurseForge is deliberately not wired through a widget or a scraped endpoint. The keyless route
 * serves metadata and page links but no direct download, so "install" would be a guess: the honest
 * options are the operator's own API key or nothing, and nothing is what happens here until someone
 * configures one.
 *
 * <p>Every query is a pure function of the URL and the JSON that came back, so the parsers are tested
 * against recorded answers rather than the internet's mood.
 */
public final class Marketplace {

    /** How the catalogue reaches the network. Injected so tests never touch it. */
    public interface Fetcher {
        String get(String url) throws IOException, InterruptedException;
    }

    /** One project in a list of results. */
    public record Project(String id, String slug, String title, String description, String author,
                          String iconUrl, long downloads, String projectType, List<String> loaders,
                          List<String> gameVersions) {
    }

    /** One installable file: a plugin jar, a mod jar or a datapack zip. */
    public record FileVersion(String versionId, String versionNumber, String fileName, String url,
                              String sha1, long size, List<String> gameVersions, List<String> loaders,
                              boolean release) {
    }

    private static final String API = "https://api.modrinth.com/v2";
    private static final String USER_AGENT = "hydra-core/1.0 (minecraft panel)";

    /** Where a plugin or mod is looked for. */
    public enum Source {
        MODRINTH,
        CURSEFORGE
    }

    private final Fetcher fetcher;
    private final CurseForge curseForge;

    public Marketplace(Fetcher fetcher) {
        this(fetcher, null);
    }

    public Marketplace(Fetcher fetcher, CurseForge curseForge) {
        this.fetcher = fetcher;
        this.curseForge = curseForge;
    }

    /** True when CurseForge can be offered as a second source. */
    public boolean hasCurseForge() {
        return curseForge != null;
    }

    /** Searches one source. CurseForge needs its launcher key; Modrinth needs nothing. */
    public List<Project> search(Source source, String query, String projectType, String loader, String gameVersion,
                                int limit, int offset) throws IOException, InterruptedException {
        if (source == Source.CURSEFORGE) {
            return curseForgeSearch(query, projectType, loader, gameVersion, limit, offset);
        }
        return search(query, projectType, loader, gameVersion, limit, offset);
    }

    /** The newest file that fits, from one source. */
    public Optional<FileVersion> best(Source source, String projectId, String loader, String gameVersion)
            throws IOException, InterruptedException {
        if (source == Source.CURSEFORGE) {
            return curseForgeBest(projectId, loader, gameVersion);
        }
        return best(projectId, loader, gameVersion);
    }

    private List<Project> curseForgeSearch(String query, String projectType, String loader, String gameVersion,
                                          int limit, int offset) throws IOException, InterruptedException {
        if (curseForge == null) {
            throw new IOException("this panel was built without the CurseForge catalogue");
        }
        boolean plugin = "plugin".equalsIgnoreCase(projectType == null ? "" : projectType.trim());
        List<Project> projects = new ArrayList<>();
        for (CurseForge.Project mod : curseForge.search(query, plugin, gameVersion, loader, limit, offset)) {
            projects.add(new Project(String.valueOf(mod.id()), mod.slug(), mod.name(), mod.summary(), mod.author(),
                    mod.iconUrl(), mod.downloads(), mod.projectType(), List.of(), List.of()));
        }
        return projects;
    }

    private Optional<FileVersion> curseForgeBest(String projectId, String loader, String gameVersion)
            throws IOException, InterruptedException {
        if (curseForge == null) {
            throw new IOException("this panel was built without the CurseForge catalogue");
        }
        long modId;
        try {
            modId = Long.parseLong(projectId.trim());
        } catch (NumberFormatException e) {
            throw new IOException("CurseForge identifies a project by number, not by <" + projectId + ">");
        }
        return curseForge.best(modId, gameVersion, loader).map(file -> new FileVersion(
                String.valueOf(file.fileId()), file.versionName(), file.fileName(), file.url(), file.sha1(),
                file.size(), file.gameVersions(), file.loaders(), file.release()));
    }

    /** The live catalogue. Modrinth asks for a user agent that identifies the client. */
    public static Marketplace overHttp() {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        return new Marketplace(url -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Modrinth answered " + response.statusCode() + " for " + url);
            }
            return response.body();
        }, CurseForge.overHttp());
    }

    /**
     * Searches for something installable.
     *
     * @param projectType {@code mod}, {@code plugin} or {@code datapack}; blank searches all
     * @param loader      a Modrinth loader name ({@code fabric}, {@code paper}, …), or blank
     * @param gameVersion a Minecraft version, or blank
     */
    public List<Project> search(String query, String projectType, String loader, String gameVersion, int limit,
                                int offset) throws IOException, InterruptedException {
        StringBuilder facets = new StringBuilder("[");
        if (projectType != null && !projectType.isBlank()) {
            facets.append("[\"project_type:").append(projectType.trim().toLowerCase(Locale.ROOT)).append("\"]");
        }
        if (loader != null && !loader.isBlank()) {
            facets.append(facets.length() > 1 ? "," : "")
                    .append("[\"categories:").append(loader.trim().toLowerCase(Locale.ROOT)).append("\"]");
        }
        if (gameVersion != null && !gameVersion.isBlank()) {
            facets.append(facets.length() > 1 ? "," : "")
                    .append("[\"versions:").append(gameVersion.trim()).append("\"]");
        }
        facets.append("]");

        String url = API + "/search?query=" + encode(query == null ? "" : query)
                + "&limit=" + Math.max(1, Math.min(limit, 50))
                + "&offset=" + Math.max(0, offset)
                + "&index=relevance"
                + (facets.length() > 2 ? "&facets=" + encode(facets.toString()) : "");
        JsonObject answer = parse(fetcher.get(url), url);
        JsonArray hits = answer.has("hits") ? answer.getAsJsonArray("hits") : new JsonArray();
        List<Project> projects = new ArrayList<>();
        for (JsonElement hit : hits) {
            JsonObject object = hit.getAsJsonObject();
            projects.add(new Project(
                    string(object, "project_id"),
                    string(object, "slug"),
                    string(object, "title"),
                    string(object, "description"),
                    string(object, "author"),
                    string(object, "icon_url"),
                    object.has("downloads") ? object.get("downloads").getAsLong() : 0L,
                    string(object, "project_type"),
                    list(object, "categories"),
                    list(object, "versions")));
        }
        return projects;
    }

    /** The versions of one project that fit this server, newest viable first. */
    public List<FileVersion> versions(String projectIdOrSlug, String loader, String gameVersion)
            throws IOException, InterruptedException {
        StringBuilder url = new StringBuilder(API + "/project/" + encode(projectIdOrSlug) + "/version");
        List<String> parameters = new ArrayList<>();
        if (loader != null && !loader.isBlank()) {
            parameters.add("loaders=" + encode("[\"" + loader.trim().toLowerCase(Locale.ROOT) + "\"]"));
        }
        if (gameVersion != null && !gameVersion.isBlank()) {
            parameters.add("game_versions=" + encode("[\"" + gameVersion.trim() + "\"]"));
        }
        if (!parameters.isEmpty()) {
            url.append('?').append(String.join("&", parameters));
        }
        JsonArray array = JsonParser.parseString(fetcher.get(url.toString())).getAsJsonArray();
        List<FileVersion> versions = new ArrayList<>();
        for (JsonElement element : array) {
            FileVersion version = fileOf(element.getAsJsonObject());
            if (version != null) {
                versions.add(version);
            }
        }
        // A release first, then the newest of whatever is left: the operator asked for a plugin, not for a
        // beta that happens to be newer.
        versions.sort((left, right) -> {
            if (left.release() != right.release()) {
                return left.release() ? -1 : 1;
            }
            return Versions.compare(right.versionNumber(), left.versionNumber());
        });
        return versions;
    }

    /** The newest file that fits, or empty when the project has nothing for this server. */
    public Optional<FileVersion> best(String projectIdOrSlug, String loader, String gameVersion)
            throws IOException, InterruptedException {
        List<FileVersion> versions = versions(projectIdOrSlug, loader, gameVersion);
        return versions.isEmpty() ? Optional.empty() : Optional.of(versions.get(0));
    }

    private static FileVersion fileOf(JsonObject version) {
        JsonArray files = version.has("files") ? version.getAsJsonArray("files") : new JsonArray();
        JsonObject chosen = null;
        for (JsonElement element : files) {
            JsonObject file = element.getAsJsonObject();
            if (file.has("primary") && file.get("primary").getAsBoolean()) {
                chosen = file;
                break;
            }
        }
        if (chosen == null && !files.isEmpty()) {
            chosen = files.get(0).getAsJsonObject();
        }
        if (chosen == null || !chosen.has("url")) {
            return null;
        }
        JsonObject hashes = chosen.has("hashes") ? chosen.getAsJsonObject("hashes") : new JsonObject();
        return new FileVersion(
                string(version, "id"),
                string(version, "version_number"),
                string(chosen, "filename"),
                string(chosen, "url"),
                string(hashes, "sha1"),
                chosen.has("size") ? chosen.get("size").getAsLong() : 0L,
                list(version, "game_versions"),
                list(version, "loaders"),
                "release".equals(string(version, "version_type")));
    }

    private static JsonObject parse(String body, String url) throws IOException {
        try {
            return JsonParser.parseString(body).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("Modrinth's answer for " + url + " could not be read", e);
        }
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static List<String> list(JsonObject object, String key) {
        List<String> values = new ArrayList<>();
        JsonElement element = object.get(key);
        if (element != null && element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                if (!item.isJsonNull()) {
                    values.add(item.getAsString());
                }
            }
        }
        return List.copyOf(values);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}