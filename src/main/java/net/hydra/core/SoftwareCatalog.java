package net.hydra.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where server cores come from.
 *
 * <p>Every provider is asked the same three questions - which Minecraft versions exist, which build
 * to take, and what it publishes to prove the download - and each answers in its own shape. The
 * shapes below were read off the live services rather than guessed, because a catalogue that
 * invents an API is a catalogue that downloads nothing.
 *
 * <p>Notable, and verified: PaperMC's old API answers {@code 410 sunset} and is dead; the live one
 * is {@code fill.papermc.io/v3} and it publishes a SHA-256 plus the minimum Java and the JVM flags
 * its own maintainers recommend for that exact version.
 *
 * <p>The network is behind {@link Fetcher} so the parsers can be tested against recorded answers
 * instead of against the internet.
 */
public final class SoftwareCatalog {

    /** How the catalogue reaches the providers. Injected so tests never touch the network. */
    public interface Fetcher {
        String get(String url) throws IOException, InterruptedException;

        /**
         * True when that URL answers with a JSON array that has at least one element.
         *
         * <p>It exists for one question that is worth a few bytes rather than a hundred kilobytes: does this
         * Minecraft version have a stable build? The answer is either {@code []} or a list of builds whose
         * commit messages are nearly all of it, so the HTTP side asks for three bytes and closes the body,
         * while anything else can simply fetch it.
         */
        default boolean hasAny(String url) throws IOException, InterruptedException {
            String body = get(url);
            return body != null && !body.isBlank() && !"[]".equals(body.trim());
        }
    }

    /** One core someone can install. */
    public record Choice(String id, String name, String note) {
    }

    private static final String PAPER_API = "https://fill.papermc.io/v3";
    private static final String VANILLA_MANIFEST = "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String PURPUR_API = "https://api.purpurmc.org/v2/purpur";
    private static final String FABRIC_API = "https://meta.fabricmc.net/v2";
    private static final String FORGE_PROMOTIONS =
            "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json";
    private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/net/minecraftforge/forge";
    private static final String NEOFORGE_API =
            "https://maven.neoforged.net/api/maven/versions/releases/net/neoforged/neoforge";
    private static final String NEOFORGE_COMPAT_API =
            "https://maven.neoforged.net/api/maven/versions/releases/net/neoforged/forge";
    private static final String NEOFORGE_MAVEN = "https://maven.neoforged.net/releases/net/neoforged/neoforge";
    private static final String NEOFORGE_COMPAT_MAVEN = "https://maven.neoforged.net/releases/net/neoforged/forge";

    /** The projects the Paper API serves, with the names the panel shows. */
    private static final Map<String, String> PAPER_PROJECTS = Map.of(
            "paper", "Paper",
            "velocity", "Velocity",
            "folia", "Folia");

    /**
     * BungeeCord has no API of its own: it publishes one jar per successful CI build, and no checksum to
     * verify it against. The catalogue says exactly that instead of pretending otherwise.
     */
    private static final String BUNGEECORD_JAR =
            "https://ci.md-5.net/job/BungeeCord/lastSuccessfulBuild/artifact/bootstrap/target/BungeeCord.jar";

    private static final List<Choice> CHOICES = List.of(
            new Choice("paper", "Paper", "The usual choice for a survival or plugin server."),
            new Choice("purpur", "Purpur", "Paper with more configuration and more features."),
            new Choice("vanilla", "Vanilla", "The official server, unmodified."),
            new Choice("fabric", "Fabric", "A light mod loader for modern versions."),
            new Choice("forge", "Forge", "The loader most modpacks are still built for."),
            new Choice("neoforge", "NeoForge", "The fork of Forge that modern modpacks moved to."),
            new Choice("folia", "Folia", "Paper with regionised threading, for many players."),
            new Choice("velocity", "Velocity", "A proxy that fronts several servers."),
            new Choice("bungeecord", "BungeeCord", "The classic proxy, from its own CI. No checksum is"
                    + " published for it."),
            new Choice("custom", "Custom core", "Bring your own jar; nothing is downloaded for you."));

    private final Fetcher fetcher;
    /** Version lists by project, remembered for {@link #VERSIONS_TTL}. */
    private final Map<String, CachedVersions> versions = new ConcurrentHashMap<>();

    /**
     * How long a provider's version list is trusted.
     *
     * <p>Paper publishes a Minecraft version the day it is released and a stable build for it days later, so
     * the list is worth refreshing - but not on every request for it.
     */
    private static final Duration VERSIONS_TTL = Duration.ofMinutes(15);

    private record CachedVersions(JsonObject document, List<String> versions,
                                  Map<String, Boolean> stability, long expiresAtMillis) {
        boolean fresh(long now) {
            return now < expiresAtMillis;
        }
    }

    public SoftwareCatalog(Fetcher fetcher) {
        this.fetcher = fetcher;
    }

    /** The default catalogue: the network, with a browser-like user agent. */
    public static SoftwareCatalog overHttp() {
        HttpClient client = HttpClients.shared();
        return new SoftwareCatalog(new Fetcher() {
            @Override
            public String get(String url) throws IOException, InterruptedException {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("User-Agent", "hydra-core")
                        .header("Accept", "application/json")
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 != 2) {
                    throw new IOException("the provider answered " + response.statusCode() + " for " + url);
                }
                return response.body();
            }

            @Override
            public boolean hasAny(String url) throws IOException, InterruptedException {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("User-Agent", "hydra-core")
                        .header("Accept", "application/json")
                        .header("Range", "bytes=0-2")
                        .GET()
                        .build();
                HttpResponse<InputStream> response =
                        client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream body = response.body()) {
                    if (response.statusCode() / 100 != 2) {
                        throw new IOException("the provider answered " + response.statusCode() + " for " + url);
                    }
                    // "[]" is the empty answer and everything else starts with a "[" and a build.
                    return !new String(body.readNBytes(3), StandardCharsets.UTF_8).trim().startsWith("[]");
                }
            }
        });
    }

    public static List<Choice> choices() {
        return CHOICES;
    }

    public static boolean knows(String provider) {
        if (provider == null || provider.isBlank()) {
            return false;
        }
        String clean = provider.trim().toLowerCase(java.util.Locale.ROOT);
        return PAPER_PROJECTS.containsKey(clean) || "purpur".equals(clean)
                || "vanilla".equals(clean) || "fabric".equals(clean)
                || "forge".equals(clean) || "neoforge".equals(clean) || "custom".equals(clean)
                || "bungeecord".equals(clean);
    }

    /** The Minecraft versions a provider can serve, newest first. */
    public List<String> minecraftVersions(String provider) throws IOException, InterruptedException {
        String clean = requireKnown(provider);
        return switch (clean) {
            case "vanilla" -> vanillaVersions();
            case "fabric" -> fabricVersions();
            case "purpur" -> purpurVersions();
            case "forge" -> forgeVersions();
            case "neoforge" -> neoforgeVersions();
            case "bungeecord" -> List.of("latest");
            case "custom" -> List.of();
            default -> paperIndex(clean).versions();
        };
    }

    /**
     * Resolves one installable core. {@code build} may be null, in which case the newest stable
     * build is taken.
     */
    public Software resolve(String provider, String version, String build)
            throws IOException, InterruptedException {
        String clean = requireKnown(provider);
        return switch (clean) {
            case "vanilla" -> vanilla(version);
            case "fabric" -> fabric(version, build);
            case "purpur" -> purpur(version, build);
            case "forge" -> forge(version, build);
            case "neoforge" -> neoforge(version, build);
            case "bungeecord" -> bungeecord();
            case "custom" -> throw new IOException(
                    "a custom core is not downloaded: upload your jar in Files and name it in Startup");
            default -> paper(clean, version, build);
        };
    }

    private static String requireKnown(String provider) throws IOException {
        if (provider == null || provider.isBlank()) {
            throw new IOException("no software was chosen");
        }
        String clean = provider.trim().toLowerCase(java.util.Locale.ROOT);
        if (!knows(clean)) {
            throw new IOException("this core does not know how to install <" + provider + ">");
        }
        return clean;
    }

    // ------------------------------------------------------------------ Paper family

    /** The project index already lists the build numbers. Fetch build details only for selected versions. */
    private CachedVersions paperIndex(String project) throws IOException, InterruptedException {
        CachedVersions cached = versions.get(project);
        if (cached != null && cached.fresh(System.currentTimeMillis())) {
            return cached;
        }
        JsonObject document = json(PAPER_API + "/projects/" + project + "/versions").getAsJsonObject();
        List<String> listed = new ArrayList<>();
        for (JsonElement group : document.getAsJsonArray("versions")) {
            JsonObject entry = group.getAsJsonObject();
            if (entry.has("builds") && entry.getAsJsonArray("builds").isEmpty()) {
                continue;
            }
            listed.add(entry.getAsJsonObject("version").get("id").getAsString());
        }
        CachedVersions result = new CachedVersions(document, List.copyOf(stableOnly(listed)),
                new ConcurrentHashMap<>(), System.currentTimeMillis() + VERSIONS_TTL.toMillis());
        versions.put(project, result);
        return result;
    }

    /** Only the newest candidates need a channel check. An unavailable channel endpoint leaves the list usable. */
    public String defaultVersion(String provider, List<String> offered) throws InterruptedException {
        if (offered.isEmpty()) {
            return "";
        }
        String project = provider.trim().toLowerCase(java.util.Locale.ROOT);
        if (PAPER_PROJECTS.containsKey(project)) {
            for (String candidate : offered) {
                try {
                    if (stableBuild(project, candidate)) {
                        return candidate;
                    }
                } catch (IOException unavailable) {
                    break;
                }
            }
        }
        return offered.get(0);
    }

    public boolean stableBuild(String provider, String version) throws IOException, InterruptedException {
        String clean = provider == null ? "" : provider.trim().toLowerCase(java.util.Locale.ROOT);
        if (!PAPER_PROJECTS.containsKey(clean) || version == null || version.isBlank()) {
            return true;
        }
        CachedVersions cached = versions.get(clean);
        if (cached != null && !cached.fresh(System.currentTimeMillis())) {
            cached = null;
        }
        Boolean remembered = cached == null ? null : cached.stability().get(version);
        if (remembered != null) {
            return remembered;
        }
        boolean stable = fetcher.hasAny(PAPER_API + "/projects/" + clean + "/versions/" + version
                + "/builds?channel=STABLE");
        if (cached != null && cached.versions().contains(version)) {
            cached.stability().put(version, stable);
        }
        return stable;
    }

    /**
     * Prereleases are not what an operator means by "a version".
     *
     * <p>A list that offers 1.21.11-rc3 next to 1.21.10 makes the useful entries harder to find, and the
     * one thing nobody wants on a server with players is a release candidate they did not ask for. When a
     * provider publishes nothing but prereleases, they are still offered - an empty list would be worse.
     */
    static List<String> stableOnly(List<String> versions) {
        List<String> stable = new ArrayList<>();
        for (String version : versions) {
            String lower = version == null ? "" : version.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("-pre") || lower.contains("-rc") || lower.contains("snapshot")
                    || lower.matches("\\d{2}w\\d{2}[a-z]?")) {
                continue;
            }
            stable.add(version);
        }
        return stable.isEmpty() ? versions : stable;
    }

    /** BungeeCord, as far as anything can be known about it: one jar, no version, no checksum. */
    private Software bungeecord() {
        return new Software("bungeecord", "BungeeCord", "latest", "", "BungeeCord.jar", BUNGEECORD_JAR, "",
                Software.Checksum.NONE, 0L, 17, List.of(), false);
    }

    private Software paper(String project, String version, String build)
            throws IOException, InterruptedException {
        CachedVersions index = paperIndex(project);
        JsonObject root = index.document();
        List<String> offered = index.versions();
        if (offered.isEmpty()) {
            throw new IOException(project + " serves no Minecraft version at all");
        }
        String cleanVersion = version == null || version.isBlank() ? defaultVersion(project, offered) : version.trim();
        int minimumJava = 21;
        List<String> flags = List.of();
        boolean known = false;
        for (JsonElement group : root.getAsJsonArray("versions")) {
            JsonObject metadata = group.getAsJsonObject().getAsJsonObject("version");
            if (!metadata.get("id").getAsString().equals(cleanVersion)) {
                continue;
            }
            known = true;
            if (metadata.has("java")) {
                JsonObject java = metadata.getAsJsonObject("java");
                if (java.has("version") && java.getAsJsonObject("version").has("minimum")) {
                    minimumJava = java.getAsJsonObject("version").get("minimum").getAsInt();
                }
                if (java.has("flags") && java.getAsJsonObject("flags").has("recommended")) {
                    flags = strings(java.getAsJsonObject("flags").getAsJsonArray("recommended"));
                }
            }
        }
        if (!known) {
            throw new IOException(PAPER_PROJECTS.getOrDefault(project, project) + " does not serve Minecraft "
                    + cleanVersion);
        }

        JsonArray builds = json(PAPER_API + "/projects/" + project + "/versions/" + cleanVersion + "/builds")
                .getAsJsonArray();
        JsonObject chosen = null;
        JsonObject newest = null;
        for (JsonElement element : builds) {
            JsonObject candidate = element.getAsJsonObject();
            if (newest == null) {
                newest = candidate;
            }
            if (build != null && !build.isBlank()) {
                if (String.valueOf(candidate.get("id").getAsInt()).equals(build.trim())) {
                    chosen = candidate;
                    break;
                }
                continue;
            }
            if (candidate.has("channel") && "STABLE".equals(candidate.get("channel").getAsString())) {
                chosen = candidate;
                break;
            }
        }
        if (chosen == null && (build == null || build.isBlank()) && newest != null) {
            // A version published but not yet cut into a stable build: its own site offers the newest build, and
            // hiding the version until a stable one exists is what an operator cannot act on. The channel is
            // named before anything is fetched, so an experimental build is never installed by accident.
            chosen = newest;
            System.out.println("[hydra] no stable build of " + PAPER_PROJECTS.getOrDefault(project, project)
                + " " + cleanVersion + " is published yet; using build " + chosen.get("id").getAsInt()
                + " (" + (chosen.has("channel") ? chosen.get("channel").getAsString() : "unknown") + ")");
        }
        if (chosen == null) {
            throw new IOException("no build of " + project + " " + cleanVersion
                + (build == null || build.isBlank() ? " is published yet" : " has number " + build));
        }
        if (build == null || build.isBlank()) {
            index.stability().put(cleanVersion, chosen.has("channel")
                    && "STABLE".equals(chosen.get("channel").getAsString()));
        }
        JsonObject download = chosen.getAsJsonObject("downloads").getAsJsonObject("server:default");
        String checksum = download.has("checksums")
                ? download.getAsJsonObject("checksums").get("sha256").getAsString() : "";
        return new Software(project, PAPER_PROJECTS.getOrDefault(project, project), cleanVersion,
                String.valueOf(chosen.get("id").getAsInt()), download.get("name").getAsString(),
                download.get("url").getAsString(), checksum,
                checksum.isEmpty() ? Software.Checksum.NONE : Software.Checksum.SHA256,
                download.has("size") ? download.get("size").getAsLong() : 0L, minimumJava, flags, false);
    }

    // ------------------------------------------------------------------ Vanilla

    private List<String> vanillaVersions() throws IOException, InterruptedException {
        List<String> releases = new ArrayList<>();
        for (JsonElement element : json(VANILLA_MANIFEST).getAsJsonObject().getAsJsonArray("versions")) {
            JsonObject version = element.getAsJsonObject();
            if ("release".equals(version.get("type").getAsString())) {
                releases.add(version.get("id").getAsString());
            }
        }
        return releases;
    }

    private Software vanilla(String version) throws IOException, InterruptedException {
        JsonObject manifest = json(VANILLA_MANIFEST).getAsJsonObject();
        String wanted = version == null || version.isBlank()
                ? manifest.getAsJsonObject("latest").get("release").getAsString()
                : version.trim();
        String url = null;
        for (JsonElement element : manifest.getAsJsonArray("versions")) {
            JsonObject candidate = element.getAsJsonObject();
            if (candidate.get("id").getAsString().equals(wanted)) {
                url = candidate.get("url").getAsString();
                break;
            }
        }
        if (url == null) {
            throw new IOException("Mojang does not publish a version called <" + wanted + ">");
        }
        JsonObject document = json(url).getAsJsonObject();
        JsonObject server = document.getAsJsonObject("downloads").getAsJsonObject("server");
        if (server == null) {
            throw new IOException("Mojang publishes no server jar for " + wanted);
        }
        return new Software("vanilla", "Vanilla", wanted, "", "server.jar", server.get("url").getAsString(),
                server.get("sha1").getAsString(), Software.Checksum.SHA1,
                server.has("size") ? server.get("size").getAsLong() : 0L, javaFrom(document, wanted),
                List.of(), false);
    }

    // ------------------------------------------------------------------ Fabric

    private List<String> fabricVersions() throws IOException, InterruptedException {
        List<String> versions = new ArrayList<>();
        for (JsonElement element : json(FABRIC_API + "/versions/game").getAsJsonArray()) {
            JsonObject version = element.getAsJsonObject();
            if (version.has("stable") && version.get("stable").getAsBoolean()) {
                versions.add(version.get("version").getAsString());
            }
        }
        return stableOnly(versions);
    }

    private Software fabric(String version) throws IOException, InterruptedException {
        return fabric(version, null);
    }

    /**
     * Fabric, optionally on the loader version a modpack asked for.
     *
     * <p>A pack records the exact loader it was built against, and "newest" is not the same thing: a pack
     * whose mods are written for one loader version is a pack that may not start on another.
     */
    private Software fabric(String version, String loaderVersion) throws IOException, InterruptedException {
        List<String> games = fabricVersions();
        String wanted = version == null || version.isBlank() ? games.get(0) : version.trim();
        JsonArray loaders = json(FABRIC_API + "/versions/loader/" + wanted).getAsJsonArray();
        if (loaders.isEmpty()) {
            throw new IOException("Fabric has no loader for Minecraft " + wanted);
        }
        String loader = loaders.get(0).getAsJsonObject().getAsJsonObject("loader").get("version").getAsString();
        if (loaderVersion != null && !loaderVersion.isBlank()) {
            String requested = loaderVersion.trim();
            boolean known = loaders.asList().stream()
                    .anyMatch(element -> requested.equals(element.getAsJsonObject().getAsJsonObject("loader")
                            .get("version").getAsString()));
            if (!known) {
                throw new IOException("Fabric has no loader " + requested + " for Minecraft " + wanted);
            }
            loader = requested;
        }
        JsonArray installers = json(FABRIC_API + "/versions/installer").getAsJsonArray();
        String installer = installers.get(0).getAsJsonObject().get("version").getAsString();
        String fileName = "fabric-server-mc." + wanted + "-loader." + loader + "-launcher." + installer + ".jar";
        return new Software("fabric", "Fabric", wanted, loader, fileName,
                FABRIC_API + "/versions/loader/" + wanted + "/" + loader + "/" + installer + "/server/jar",
                "", Software.Checksum.NONE, 0L, javaForMinecraft(wanted), List.of(), false);
    }

    // ------------------------------------------------------------------ Purpur

    private List<String> purpurVersions() throws IOException, InterruptedException {
        JsonObject document = json(PURPUR_API).getAsJsonObject();
        List<String> versions = strings(document.getAsJsonArray("versions"));
        java.util.Collections.reverse(versions);
        return stableOnly(versions);
    }

    private Software purpur(String version, String build) throws IOException, InterruptedException {
        String wanted = version == null || version.isBlank() ? purpurVersions().get(0) : version.trim();
        JsonObject latest = json(PURPUR_API + "/" + wanted + "/latest").getAsJsonObject();
        String wantedBuild = build == null || build.isBlank() ? latest.get("build").getAsString() : build.trim();
        JsonObject details = json(PURPUR_API + "/" + wanted + "/" + wantedBuild).getAsJsonObject();
        String checksum = details.has("md5") && !details.get("md5").isJsonNull()
                ? details.get("md5").getAsString() : "";
        return new Software("purpur", "Purpur", wanted, wantedBuild, "purpur-" + wanted + "-" + wantedBuild + ".jar",
                PURPUR_API + "/" + wanted + "/" + wantedBuild + "/download", checksum,
                checksum.isEmpty() ? Software.Checksum.NONE : Software.Checksum.MD5, 0L, javaForMinecraft(wanted),
                List.of(), false);
    }

    // ------------------------------------------------------------------ Forge and NeoForge

    /**
     * Forge publishes one file listing the version it recommends and the newest one it cut for each
     * Minecraft release. Taking the recommended build is what a person installing Forge by hand does.
     */
    private JsonObject forgePromotions() throws IOException, InterruptedException {
        return json(FORGE_PROMOTIONS).getAsJsonObject().getAsJsonObject("promos");
    }

    private List<String> forgeVersions() throws IOException, InterruptedException {
        List<String> minecraftVersions = new ArrayList<>();
        for (String key : forgePromotions().keySet()) {
            if (!key.endsWith("-latest")) {
                continue;
            }
            minecraftVersions.add(key.substring(0, key.length() - "-latest".length()));
        }
        return Versions.newestFirst(minecraftVersions);
    }

    private Software forge(String version, String build) throws IOException, InterruptedException {
        JsonObject promos = forgePromotions();
        String minecraft = version == null || version.isBlank() ? forgeVersions().get(0) : version.trim();
        String forgeVersion = build == null || build.isBlank() ? promotedForge(promos, minecraft) : build.trim();
        if (forgeVersion == null) {
            throw new IOException("Forge publishes no build for Minecraft " + minecraft);
        }
        String coordinate = minecraft + "-" + forgeVersion;
        String url = FORGE_MAVEN + "/" + coordinate + "/forge-" + coordinate + "-installer.jar";
        Published published = publishedChecksum(url, "sha1");
        return new Software("forge", "Forge", minecraft, forgeVersion, "forge-installer.jar", url,
                published.value(), published.algorithm(), 0L, javaForMinecraft(minecraft), List.of(), true);
    }

    private static String promotedForge(JsonObject promos, String minecraft) {
        for (String kind : List.of("-recommended", "-latest")) {
            JsonElement value = promos.get(minecraft + kind);
            if (value != null && !value.isJsonNull()) {
                return value.getAsString();
            }
        }
        return null;
    }

    private List<String> neoforgeVersions() throws IOException, InterruptedException {
        java.util.Set<String> games = new java.util.LinkedHashSet<>();
        for (String build : neoforgeVersionList(NEOFORGE_API)) {
            String game = neoForgeMinecraft(build);
            if (game != null) {
                games.add(game);
            }
        }
        try {
            if (neoforgeVersionList(NEOFORGE_COMPAT_API).stream().anyMatch(v -> v.startsWith("1.20.1-"))) {
                games.add("1.20.1");
            }
        } catch (IOException unavailable) {
            // The separate legacy repository must not prevent picking a modern version.
        }
        return Versions.newestFirst(new ArrayList<>(games));
    }

    /** 21.0.x targets 1.21, 21.1.x targets 1.21.1, and 26.1.0.x targets 26.1. */
    private static String neoForgeMinecraft(String build) {
        if (build.contains("+")) {
            return null; // snapshot or prerelease coordinate
        }
        String[] parts = build.split("-", 2)[0].split("\\.");
        if ((parts.length != 3 && parts.length != 4)
                || !java.util.Arrays.stream(parts).allMatch(part -> part.matches("[0-9]+"))) {
            return null;
        }
        String base = parts.length == 3 ? "1." + parts[0] : parts[0] + "." + parts[1];
        String patch = parts[parts.length - 2];
        return "0".equals(patch) ? base : base + "." + patch;
    }

    private Software neoforge(String version, String build) throws IOException, InterruptedException {
        if (version == null || version.isBlank()) {
            throw new IOException("choose a Minecraft version: a NeoForge build belongs to exactly one");
        }
        String minecraft = version.trim();
        if ("1.20.1".equals(minecraft)) {
            return neoforgeForOneTwentyOne(build);
        }
        List<String> matching = new ArrayList<>();
        for (String candidate : neoforgeVersionList(NEOFORGE_API)) {
            if (minecraft.equals(neoForgeMinecraft(candidate))) {
                matching.add(candidate);
            }
        }
        if (matching.isEmpty()) {
            throw new IOException("NeoForge has no build for Minecraft " + minecraft
                    + "; its own release line starts at 1.20.2 (1.20.1 is served by NeoForge's Forge-compatible line)");
        }
        String chosen = build == null || build.isBlank() ? preferredNeoForge(matching) : build.trim();
        if (!matching.contains(chosen)) {
            throw new IOException("NeoForge has no build " + chosen + " for Minecraft " + minecraft);
        }
        String url = NEOFORGE_MAVEN + "/" + chosen + "/neoforge-" + chosen + "-installer.jar";
        Published published = publishedChecksum(url, "sha1");
        return new Software("neoforge", "NeoForge", minecraft, chosen, "neoforge-installer.jar", url,
                published.value(), published.algorithm(), 0L, javaForMinecraft(minecraft), List.of(), true);
    }

    /** The 1.20.1 line lives under {@code net/neoforged/forge} and its versions carry the prefix. */
    private Software neoforgeForOneTwentyOne(String build) throws IOException, InterruptedException {
        List<String> matching = new ArrayList<>();
        for (String candidate : neoforgeVersionList(NEOFORGE_COMPAT_API)) {
            if (candidate.startsWith("1.20.1-")) {
                matching.add(candidate);
            }
        }
        if (matching.isEmpty()) {
            throw new IOException("NeoForge's 1.20.1 line is not answering; try Forge for this version");
        }
        String chosen = build == null || build.isBlank()
                ? Versions.newestFirst(matching).get(0)
                : (build.startsWith("1.20.1-") ? build.trim() : "1.20.1-" + build.trim());
        if (!matching.contains(chosen)) {
            throw new IOException("NeoForge has no build " + chosen + " for Minecraft 1.20.1");
        }
        String url = NEOFORGE_COMPAT_MAVEN + "/" + chosen + "/forge-" + chosen + "-installer.jar";
        Published published = publishedChecksum(url, "sha1");
        return new Software("neoforge", "NeoForge (1.20.1 line)", "1.20.1", chosen, "neoforge-installer.jar", url,
                published.value(), published.algorithm(), 0L, 17, List.of(), true);
    }

    private List<String> neoforgeVersionList(String api) throws IOException, InterruptedException {
        JsonObject document = json(api).getAsJsonObject();
        return document.has("versions") ? strings(document.getAsJsonArray("versions")) : List.of();
    }

    /**
     * A beta is only chosen when there is nothing else: an operator who did not ask for a prerelease
     * should not be given one, which is exactly what "newest" would do here.
     */
    private static String preferredNeoForge(List<String> versions) {
        List<String> stable = new ArrayList<>();
        for (String candidate : versions) {
            if (!candidate.contains("-")) {
                stable.add(candidate);
            }
        }
        List<String> pool = stable.isEmpty() ? versions : stable;
        return Versions.newestFirst(pool).get(0);
    }

    private record Published(String value, Software.Checksum algorithm) {
    }

    /**
     * Maven hosts publish the digest next to the artefact. Taking it means a Forge or NeoForge install
     * is verified like every other download; when the host does not publish one we say so instead of
     * inventing a value.
     */
    private Published publishedChecksum(String url, String algorithm) {
        final String body;
        try {
            body = fetcher.get(url + "." + algorithm);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Published("", Software.Checksum.NONE);
        } catch (IOException e) {
            return new Published("", Software.Checksum.NONE);
        }
        String value = body == null ? "" : body.trim().split("\\s+")[0].toLowerCase(java.util.Locale.ROOT);
        if (value.isEmpty()) {
            return new Published("", Software.Checksum.NONE);
        }
        return new Published(value, "md5".equals(algorithm) ? Software.Checksum.MD5 : Software.Checksum.SHA1);
    }

    /**
     * The Java a Minecraft version needs, from Mojang's own metadata for that version.
     *
     * <p>Asking beats a table, and this table could not keep up: the requirement moved from 8 to 17 to 21 and
     * then on, and every version newer than the last one the table knew was given a JVM it cannot run on. The
     * server then died at start with {@code UnsupportedClassVersionError} while the panel said everything was
     * fine - the requirement is named in each version's own document, the one the official launcher reads.
     *
     * <p>The table stays for the answers the document cannot give: the very old versions have no
     * {@code javaVersion}, and if Mojang cannot be reached the guess this core used before is better than
     * refusing an install for a reason the operator can do nothing about.
     */
    private int javaForMinecraft(String minecraft) {
        try {
            String url = versionDocumentUrl(minecraft);
            if (url != null) {
                return javaFrom(json(url).getAsJsonObject(), minecraft);
            }
        } catch (IOException e) {
            // Mojang did not answer; fall through to the table.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return minimumJavaFor(minecraft);
    }

    /** The document Mojang publishes for one version, or null when it does not list that version. */
    private String versionDocumentUrl(String minecraft) throws IOException, InterruptedException {
        for (JsonElement element : json(VANILLA_MANIFEST).getAsJsonObject().getAsJsonArray("versions")) {
            JsonObject candidate = element.getAsJsonObject();
            if (candidate.get("id").getAsString().equals(minecraft)) {
                return candidate.get("url").getAsString();
            }
        }
        return null;
    }

    /** What a version document names, or the historical table when it names nothing. */
    private static int javaFrom(JsonObject document, String minecraft) {
        JsonElement named = document.get("javaVersion");
        if (named != null && named.isJsonObject() && named.getAsJsonObject().has("majorVersion")) {
            return named.getAsJsonObject().get("majorVersion").getAsInt();
        }
        return minimumJavaFor(minecraft);
    }

    /**
     * The Java a Minecraft version needed before this core asked Mojang for it.
     *
     * <p>Kept as the fallback {@link #javaFrom} and {@link #javaForMinecraft} use when the metadata is silent
     * or unreachable, and <em>not</em> as the answer: a table here is what gave a newer version a JVM it could
     * not run on.
     */
    private static int minimumJavaFor(String minecraft) {
        if (Versions.compare(minecraft, "26.1") >= 0) {
            return 25;
        }
        if (Versions.compare(minecraft, "1.20.5") >= 0) {
            return 21;
        }
        return Versions.compare(minecraft, "1.17") >= 0 ? 17 : 8;
    }

    // ------------------------------------------------------------------ helpers

    private JsonElement json(String url) throws IOException, InterruptedException {
        String body = fetcher.get(url);
        try {
            return JsonParser.parseString(body);
        } catch (RuntimeException e) {
            throw new IOException("the provider's answer for " + url + " could not be read", e);
        }
    }

    private static List<String> strings(JsonArray array) {
        List<String> values = new ArrayList<>();
        for (JsonElement element : array) {
            values.add(element.getAsString());
        }
        return values;
    }
}