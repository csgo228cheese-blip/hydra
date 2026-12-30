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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Modpacks: a whole server, described by somebody else's manifest.
 *
 * <p>A pack is not a plugin and not a jar. It names the Minecraft version, the loader and the loader's
 * version, and then lists the mods - so installing one is install-the-loader-the-pack-asks-for, copy the
 * mods it lists, and apply its own overrides. Nothing about that is a choice the operator should have to
 * make, which is why the plan is read out of the pack rather than asked for.
 *
 * <p>Two formats, one shape: Modrinth's {@code .mrpack} (a zip with {@code modrinth.index.json}, and the
 * one the format was designed for - every file carries {@code env.client}/{@code env.server}) and
 * CurseForge's zip with {@code manifest.json} (which instead points at a separate file the author uploads
 * as the server pack). Where the two disagree about what a server gets, the pack's own metadata decides,
 * and what it does not say is said out loud rather than guessed: a pack with no server side is installed
 * only after the operator is told what that means.
 */
public final class Modpacks {

    public enum Source {
        MODRINTH("Modrinth"),
        CURSEFORGE("CurseForge");

        private final String label;

        Source(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        public static Optional<Source> of(String raw) {
            if (raw == null) {
                return Optional.empty();
            }
            for (Source source : values()) {
                if (source.name().equalsIgnoreCase(raw.trim())) {
                    return Optional.of(source);
                }
            }
            return Optional.empty();
        }
    }

    /** One pack in a list of results. */
    public record Entry(Source source, String projectId, String slug, String title, String description,
                        String author, String iconUrl, long downloads, String projectType) {
    }

    /** One installable revision of a pack, as much as can be known before downloading it. */
    public record Release(String versionId, String name, String minecraft, String loader, long size) {
    }

    /**
     * What installing a pack will do, read from the pack itself.
     *
     * <p>The archive is already downloaded at this point: a pack's loader version and its server side live
     * inside it and nowhere else, so the plan is not a guess about what the pack contains.
     */
    public record Plan(Source source, String projectId, String projectName, String versionId, String versionName,
                       String minecraft, String loader, String loaderVersion, Path archive, String archiveName,
                       String archiveUrl, String archiveSha1, long archiveSize, boolean serverSide, String note,
                       int mods, int clientOnly, int optional, String format) {

        /** True when the operator has to be told what they are doing before it happens. */
        public boolean needsConfirmation() {
            return !serverSide;
        }
    }

    /** How the two APIs are reached. Injected so tests never touch the network. */
    public interface Fetcher {
        String get(String url) throws IOException, InterruptedException;
    }

    /** What every file of a pack becomes, before it is downloaded. */
    record Member(String path, String url, String sha1, long size, boolean forServer) {
    }

    private static final String MODRINTH_API = "https://api.modrinth.com/v2";
    private static final String USER_AGENT = "hydra-core/1.0 (minecraft panel)";

    /** Packs are usually a few hundred megabytes; the plan holds the archive only until it is installed. */
    private static final long MAX_ARCHIVE_BYTES = 2L * 1024 * 1024 * 1024;

    private final Fetcher fetcher;
    private final Marketplace modrinth;
    private final CurseForge curseForge;
    private final Path workDirectory;

    /** The live catalogue. */
    public static Modpacks overHttp(Path volumeRoot, Marketplace modrinth, CurseForge curseForge) {
        java.net.http.HttpClient client = HttpClients.shared();
        return new Modpacks(url -> {
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(60))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> response = client.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Modrinth answered " + response.statusCode() + " for " + url);
            }
            return response.body();
        }, modrinth, curseForge, volumeRoot.resolve("runtime").resolve("modpacks"));
    }

    public Modpacks(Fetcher fetcher, Marketplace modrinth, CurseForge curseForge, Path workDirectory) {
        this.fetcher = fetcher;
        this.modrinth = modrinth;
        this.curseForge = curseForge;
        this.workDirectory = workDirectory;
    }

    // ------------------------------------------------------------------ searching

    public List<Entry> search(Source source, String query, int limit) throws IOException, InterruptedException {
        return source == Source.MODRINTH ? searchModrinth(query, limit) : searchCurseForge(query, limit);
    }

    private List<Entry> searchModrinth(String query, int limit) throws IOException, InterruptedException {
        String url = MODRINTH_API + "/search?limit=" + Math.max(1, Math.min(limit, 40))
                + "&index=relevance&query=" + encode(query == null ? "" : query.trim())
                + "&facets=" + encode("[[\"project_type:modpack\"]]");
        JsonObject answer = JsonParser.parseString(fetcher.get(url)).getAsJsonObject();
        List<Entry> entries = new ArrayList<>();
        for (JsonElement element : answer.getAsJsonArray("hits")) {
            JsonObject hit = element.getAsJsonObject();
            entries.add(new Entry(Source.MODRINTH,
                    string(hit, "project_id"),
                    string(hit, "slug"),
                    string(hit, "title"),
                    string(hit, "description"),
                    string(hit, "author"),
                    string(hit, "icon_url"),
                    hit.has("downloads") ? hit.get("downloads").getAsLong() : 0L,
                    string(hit, "project_type")));
        }
        return entries;
    }

    private List<Entry> searchCurseForge(String query, int limit) throws IOException, InterruptedException {
        return curseForge.searchPacks(query == null ? "" : query.trim(), Math.max(1, Math.min(limit, 40)))
                .stream()
                .map(project -> new Entry(Source.CURSEFORGE, String.valueOf(project.id()), project.slug(),
                        project.name(), project.summary(), project.author(), project.iconUrl(),
                        project.downloads(), "modpack"))
                .toList();
    }

    // ------------------------------------------------------------------ releases

    /** The revisions of a pack an operator can install, newest first. */
    public List<Release> releases(Source source, String projectId, int limit)
            throws IOException, InterruptedException {
        if (source == Source.CURSEFORGE) {
            List<Release> releases = new ArrayList<>();
            for (CurseForge.FileVersion file : curseForge.files(Long.parseLong(projectId), null, null, limit)) {
                String[] split = splitGameVersions(file.gameVersions());
                releases.add(new Release(String.valueOf(file.fileId()),
                        file.release() ? file.versionName() : file.versionName() + " (beta)", split[0], split[1],
                        file.size()));
            }
            return releases;
        }
        List<Release> releases = new ArrayList<>();
        for (Marketplace.FileVersion version : modrinth.versions(projectId, null, null)) {
            if (releases.size() >= Math.max(1, limit)) {
                break;
            }
            String game = version.gameVersions().isEmpty() ? "" : version.gameVersions().get(0);
            releases.add(new Release(version.versionId(), version.versionNumber(), game,
                    loaderOf(version.loaders()).orElse(""), version.size()));
        }
        return releases;
    }

    /** Minecraft version and loader name, from a list that mixes both. */
    static String[] splitGameVersions(List<String> values) {
        String minecraft = "";
        String loader = "";
        for (String value : values == null ? List.<String>of() : values) {
            if (value == null || value.isBlank()) {
                continue;
            }
            String lower = value.toLowerCase(Locale.ROOT);
            if (KNOWN_LOADER_NAMES.contains(lower) && loader.isEmpty()) {
                loader = canonicalLoader(lower);
            } else if (minecraft.isEmpty() && value.matches("\\d+(\\.\\d+)*")) {
                minecraft = value;
            }
        }
        return new String[]{minecraft, loader};
    }

    /** Modrinth names loaders for what they are; this picks the one a pack is for. */
    static Optional<String> loaderOf(List<String> loaders) {
        for (String candidate : loaders == null ? List.<String>of() : loaders) {
            String canonical = canonicalLoader(candidate);
            if (!canonical.isEmpty()) {
                return Optional.of(canonical);
            }
        }
        return Optional.empty();
    }

    private static final List<String> KNOWN_LOADER_NAMES = List.of(
            "forge", "neoforge", "fabric", "quilt", "fabric-loader", "quilt-loader");

    /** One name for each loader, whichever spelling the source used. */
    static String canonicalLoader(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "forge" -> "forge";
            case "neoforge" -> "neoforge";
            case "fabric", "fabric-loader" -> "fabric";
            case "quilt", "quilt-loader" -> "quilt";
            default -> "";
        };
    }

    // ------------------------------------------------------------------ the plan

    /**
     * Reads a pack for real and says what installing it means.
     *
     * @param fileId the revision to install, or blank for the newest
     */
    public Plan plan(Source source, String projectId, String fileId) throws IOException, InterruptedException {
        return source == Source.MODRINTH ? planModrinth(projectId, fileId) : planCurseForge(projectId, fileId);
    }

    private Plan planModrinth(String projectId, String fileId) throws IOException, InterruptedException {
        JsonObject project = project(projectId);
        String name = string(project, "title");
        JsonObject version = fileId == null || fileId.isBlank()
                ? newestModrinthPack(projectId)
                : JsonParser.parseString(fetcher.get(MODRINTH_API + "/version/" + encode(fileId))).getAsJsonObject();
        Path archive = downloadPack(Source.MODRINTH, projectId, string(version, "id"), version);

        JsonObject index = entryJson(archive, "modrinth.index.json")
                .orElseThrow(() -> new IOException("this file is not a Modrinth modpack: it has no"
                        + " modrinth.index.json inside"));
        JsonObject dependencies = index.has("dependencies") ? index.getAsJsonObject("dependencies") : new JsonObject();
        String minecraft = string(dependencies, "minecraft");
        // The dependency key names the loader the Modrinth way ("fabric-loader"); the plan carries what the
        // catalogue calls it, and the version the pack was built against.
        Optional<String> loaderKey = loaderFromDependencies(dependencies);
        String loaderVersion = loaderKey.map(key -> string(dependencies, key)).orElse("");
        String loaderName = loaderKey.map(Modpacks::canonicalLoader).orElse("");

        int mods = 0;
        int clientOnly = 0;
        for (JsonElement element : index.has("files") ? index.getAsJsonArray("files") : new JsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }
            if (serverSide(element.getAsJsonObject())) {
                mods++;
            } else {
                clientOnly++;
            }
        }
        boolean serverSide = mods > 0;
        String note = clientOnly > 0
                ? clientOnly + " file" + (clientOnly == 1 ? "" : "s") + " in this pack are client-only and will"
                        + " be left out"
                : "";
        if (!serverSide) {
            note = "every file in this pack is marked as not for a server";
        }
        return new Plan(Source.MODRINTH, projectId, name, string(version, "id"),
                string(version, "version_number"), minecraft, loaderName, loaderVersion, archive,
                fileNameOf(version), primaryUrl(version), primarySha1(version), sizeOf(version), serverSide, note,
                mods, clientOnly, 0, "mrpack");
    }

    private Plan planCurseForge(String projectId, String fileId) throws IOException, InterruptedException {
        long modId = Long.parseLong(projectId.trim());
        CurseForge.Project project = curseForge.project(modId)
                .orElseThrow(() -> new IOException("CurseForge does not know a project " + modId));
        CurseForge.FileVersion requested = fileId == null || fileId.isBlank()
                ? curseForge.files(modId, null, null, 1).stream().findFirst()
                        .orElseThrow(() -> new IOException("this pack has no files to install"))
                : curseForge.file(modId, Long.parseLong(fileId.trim()))
                        .orElseThrow(() -> new IOException("this pack has no file " + fileId));

        // An author who published a server pack gets that one installed; anything else is a client pack and
        // the operator is told so before a hundred client mods land in mods/.
        CurseForge.FileVersion chosen = requested;
        boolean usedServerPack = requested.serverPack();
        String note = "";
        if (!usedServerPack && requested.serverPackFileId() > 0) {
            chosen = curseForge.file(modId, requested.serverPackFileId()).orElse(requested);
            usedServerPack = true;
            note = "the server pack the author published was installed instead of the client one";
        }

        // Some authors publish a *complete server* as their server pack: no manifest, just a directory with
        // the loader, the mods and the configuration in it. That is unpacked as it is - and, importantly, it
        // is not downloaded here to be read: ATM10's is 1.27 GB, and pulling that down to look at a manifest
        // that is not in it would make "install a modpack" mean "wait ten minutes before anything happens".
        if (usedServerPack && !chosen.manifestBased()) {
            String[] split = splitGameVersions(chosen.gameVersions());
            return new Plan(Source.CURSEFORGE, projectId, project.name(), String.valueOf(chosen.fileId()),
                    chosen.versionName(), split[0], split[1], "", null, chosen.fileName(), chosen.url(),
                    chosen.sha1(), chosen.size(), true,
                    (note.isEmpty() ? "" : note + "; ")
                            + "it is a ready-made server directory, so it is unpacked as it is and the loader"
                            + " it contains is kept",
                    0, 0, 0, "curseforge-files");
        }

        Path archive = downloadCurseForgePack(modId, chosen);
        JsonObject manifest = entryJson(archive, "manifest.json")
                .orElseThrow(() -> new IOException("this file is not a CurseForge modpack: it has no manifest.json"
                        + " inside"));
        JsonObject minecraft = manifest.has("minecraft") ? manifest.getAsJsonObject("minecraft") : new JsonObject();
        String gameVersion = string(minecraft, "version");
        String loader = "";
        String loaderVersion = "";
        for (JsonElement element : minecraft.has("modLoaders") ? minecraft.getAsJsonArray("modLoaders") : new JsonArray()) {
            JsonObject candidate = element.getAsJsonObject();
            boolean primary = !candidate.has("primary") || candidate.get("primary").getAsBoolean();
            String id = string(candidate, "id");
            int dash = id.indexOf('-');
            if (dash <= 0) {
                continue;
            }
            String canonical = canonicalLoader(id.substring(0, dash));
            if (canonical.isEmpty() || (!primary && !loader.isEmpty())) {
                continue;
            }
            loader = canonical;
            loaderVersion = id.substring(dash + 1);
            break;
        }

        int mods = 0;
        int optional = 0;
        for (JsonElement element : manifest.has("files") ? manifest.getAsJsonArray("files") : new JsonArray()) {
            JsonObject file = element.getAsJsonObject();
            boolean required = !file.has("required") || file.get("required").getAsBoolean();
            if (required) {
                mods++;
            } else {
                optional++;
            }
        }
        String fullNote = (note.isEmpty() ? "" : note + "; ")
                + (optional > 0 ? optional + " optional mod" + (optional == 1 ? "" : "s") + " are left out" : "");
        fullNote = fullNote.strip();
        if (!usedServerPack) {
            fullNote = "the author published no server pack for this version, so the client pack is being"
                    + " installed: some mods in it may refuse to run on a server. "
                    + (fullNote.isEmpty() ? "" : fullNote);
        }
        return new Plan(Source.CURSEFORGE, projectId, project.name(), String.valueOf(chosen.fileId()),
                chosen.versionName(), gameVersion, loader, loaderVersion, archive, chosen.fileName(), chosen.url(),
                chosen.sha1(), chosen.size(), usedServerPack, fullNote.strip(), mods, 0, optional, "curseforge");
    }

    private JsonObject project(String projectId) throws IOException, InterruptedException {
        try {
            return JsonParser.parseString(fetcher.get(MODRINTH_API + "/project/" + encode(projectId)))
                    .getAsJsonObject();
        } catch (IOException e) {
            // A slug is legal in every other call, so failing on the project is worth one retry with the id.
            throw new IOException("Modrinth does not know a project <" + projectId + ">", e);
        }
    }

    private JsonObject newestModrinthPack(String projectId) throws IOException, InterruptedException {
        String url = MODRINTH_API + "/project/" + encode(projectId) + "/version";
        JsonArray versions = JsonParser.parseString(fetcher.get(url)).getAsJsonArray();
        if (versions.isEmpty()) {
            throw new IOException("this pack has no versions to install");
        }
        // A release beats a beta; the order the API returns is already newest first within each.
        for (JsonElement element : versions) {
            if ("release".equals(string(element.getAsJsonObject(), "version_type"))) {
                return element.getAsJsonObject();
            }
        }
        return versions.get(0).getAsJsonObject();
    }

    private Path downloadPack(Source source, String projectId, String versionId, JsonObject version) throws IOException {
        JsonObject file = primaryFile(version);
        String url = string(file, "url");
        if (url.isEmpty()) {
            throw new IOException("this pack version has no downloadable file");
        }
        String name = string(file, "filename");
        Path target = targetFor(source, projectId, versionId, name.isEmpty() ? "pack.mrpack" : name);
        String sha1 = "";
        if (file.has("hashes") && file.getAsJsonObject("hashes").has("sha1")) {
            sha1 = string(file.getAsJsonObject("hashes"), "sha1");
        }
        long size = file.has("size") ? file.get("size").getAsLong() : 0L;
        download(name.isEmpty() ? "pack.mrpack" : name, url, sha1, size, target);
        return target;
    }

    private Path downloadCurseForgePack(long modId, CurseForge.FileVersion file) throws IOException {
        if (file.url() == null || file.url().isBlank()) {
            throw new IOException("CurseForge does not offer a download for this pack version: its author has"
                    + " turned API downloads off");
        }
        Path target = targetFor(Source.CURSEFORGE, String.valueOf(modId), String.valueOf(file.fileId()), file.fileName());
        download(file.fileName(), file.url(), file.sha1(), file.size(), target);
        return target;
    }

    private Path targetFor(Source source, String projectId, String versionId, String fileName) throws IOException {
        Files.createDirectories(workDirectory);
        String clean = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        return workDirectory.resolve(source.name().toLowerCase(Locale.ROOT) + "-" + projectId + "-" + versionId + "-"
                + clean);
    }

    /** Downloads the pack archive itself, verifying the checksum the provider published. */
    private void download(String fileName, String url, String sha1, long size, Path target) throws IOException {
        if (Files.isRegularFile(target)) {
            // The preview and the install are the same pack: downloading it twice is a minute of the
            // operator's time for nothing.
            return;
        }
        if (size > MAX_ARCHIVE_BYTES) {
            throw new IOException("that pack is larger than " + (MAX_ARCHIVE_BYTES / (1024 * 1024)) + " MB");
        }
        // The name on disk is the one the target was built with (it carries the source and the version), while
        // the name in the provider's URL is whatever the author called it.
        Software artifact = new Software("modpack", "Modpack", "", "", target.getFileName().toString(), url,
                sha1 == null ? "" : sha1,
                sha1 == null || sha1.isBlank() ? Software.Checksum.NONE : Software.Checksum.SHA1, size, 17,
                List.of(), false);
        try {
            new Downloader().download(artifact, target.getParent(), bytes -> {
                // A pack is fetched without a console to watch; the progress is the install that follows.
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while downloading the pack", e);
        }
    }

    private static JsonObject primaryFile(JsonObject version) {
        for (JsonElement element : version.has("files") ? version.getAsJsonArray("files") : new JsonArray()) {
            JsonObject file = element.getAsJsonObject();
            if (!file.has("primary") || file.get("primary").getAsBoolean()) {
                return file;
            }
        }
        return new JsonObject();
    }

    private static String fileNameOf(JsonObject version) {
        return string(primaryFile(version), "filename");
    }

    private static String primaryUrl(JsonObject version) {
        return string(primaryFile(version), "url");
    }

    private static String primarySha1(JsonObject version) {
        JsonObject file = primaryFile(version);
        return file.has("hashes") ? string(file.getAsJsonObject("hashes"), "sha1") : "";
    }

    private static long sizeOf(JsonObject version) {
        JsonObject file = primaryFile(version);
        return file.has("size") ? file.get("size").getAsLong() : 0L;
    }

    /** True when a Modrinth index entry belongs on a server. */
    static boolean serverSide(JsonObject file) {
        if (!file.has("env") || !file.get("env").isJsonObject()) {
            return true;
        }
        JsonObject env = file.getAsJsonObject("env");
        String server = string(env, "server");
        return server.isEmpty() || !"unsupported".equalsIgnoreCase(server);
    }

    static Optional<String> loaderFromDependencies(JsonObject dependencies) {
        for (String key : List.of("neoforge", "forge", "fabric-loader", "quilt-loader")) {
            if (dependencies.has(key) && !dependencies.get(key).isJsonNull()) {
                return Optional.of(key);
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------ installing

    /**
     * How a loader is installed. The pack layer knows which loader and which version the pack wants; how to
     * fetch and run it is the caller's business, which is also what keeps this class testable without a
     * catalogue or a network.
     */
    public interface LoaderInstaller {
        void install(String provider, String minecraft, String loaderVersion) throws Exception;
    }

    public void install(Core core, Instance instance, Plan plan, LoaderInstaller loader,
                        Consumer<String> progress) throws CoreException {
        install(core, instance, plan, loader, false, progress);
    }

    /**
     * Installs the loader the pack asks for, then the pack's own files.
     *
     * <p>The loader comes first because that is what decides where a mod belongs and whether the server can
     * read it at all; the mods follow, each verified against the checksum its manifest published, and the
     * pack's overrides are applied last so that a file the author tuned is not overwritten by a default.
     *
     * @param replaceExistingFiles true for a server built for this pack (its files are ours, so the pack's
     *                             win), false for one that already existed (the operator's files win)
     */
    public void install(Core core, Instance instance, Plan plan, LoaderInstaller loader,
                        boolean replaceExistingFiles, Consumer<String> progress) throws CoreException {
        install(core, instance, plan, loader, replaceExistingFiles, false, progress);
    }

    public void install(Core core, Instance instance, Plan plan, LoaderInstaller loader,
                        boolean replaceExistingFiles, boolean confirmed, Consumer<String> progress) throws CoreException {
        if (plan.needsConfirmation() && !confirmed) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "this pack has no server side, and installing it needs to be confirmed: " + plan.note());
        }
        if (plan.loader().isEmpty() && !"curseforge-files".equals(plan.format())) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "this pack does not say which loader it needs, so the core cannot start it");
        }
        if ("quilt".equals(plan.loader())) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "this core cannot install Quilt yet; install the loader by hand and use the jar in Startup");
        }
        Path archive = plan.archive();
        if (archive == null) {
            try {
                Path target = targetFor(plan.source(), plan.projectId(), plan.versionId(), plan.archiveName());
                download(plan.archiveName(), plan.archiveUrl(), plan.archiveSha1(), plan.archiveSize(), target);
                archive = target;
            } catch (IOException e) {
                throw new CoreException(CoreException.Kind.FAILED,
                        "the server pack could not be downloaded: " + e.getMessage(), e);
            }
        }
        Plan planWithArchive = archive.equals(plan.archive()) ? plan
                : new Plan(plan.source(), plan.projectId(), plan.projectName(), plan.versionId(), plan.versionName(),
                        plan.minecraft(), plan.loader(), plan.loaderVersion(), archive, plan.archiveName(),
                        plan.archiveUrl(), plan.archiveSha1(), plan.archiveSize(), plan.serverSide(), plan.note(),
                        plan.mods(), plan.clientOnly(), plan.optional(), plan.format());
        plan = planWithArchive;
        requireRoom(core, instance, plan);
        progress.accept("Modpack " + plan.projectName() + " " + plan.versionName() + ": Minecraft "
                + plan.minecraft() + " on " + plan.loader() + " " + plan.loaderVersion());
        if (!plan.note().isBlank()) {
            progress.accept("  note: " + plan.note());
        }
        boolean bringsItsOwnLoader = "curseforge-files".equals(plan.format());
        if (!bringsItsOwnLoader) {
            if (loader == null) {
                throw new CoreException(CoreException.Kind.INVALID,
                        "there is no catalogue to install the " + plan.loader() + " this pack needs with");
            }
            try {
                loader.install(plan.loader(), plan.minecraft(), plan.loaderVersion());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CoreException(CoreException.Kind.FAILED, "the loader install was interrupted", e);
            } catch (Exception e) {
                throw new CoreException(CoreException.Kind.FAILED,
                        "the " + plan.loader() + " " + plan.loaderVersion() + " this pack needs could not be"
                                + " installed: " + (e.getMessage() == null ? e.getClass().getSimpleName()
                                        : e.getMessage()), e);
            }
        }
        Instance installed = core.instances().stream().filter(candidate -> candidate.id().equals(instance.id()))
                .findFirst().orElse(instance);
        try {
            List<Member> members = members(plan);
            progress.accept("  " + members.size() + " files from the pack");
            Path directory = core.instanceDirectory(installed);
            long total = 0L;
            for (Member member : members) {
                Path target = directory.resolve(member.path()).normalize();
                if (!target.startsWith(directory)) {
                    progress.accept("  skipping " + member.path() + ": it points outside the server directory");
                    continue;
                }
                Files.createDirectories(target.getParent());
                Software artifact = new Software("modpack", plan.projectName(), plan.versionName(), "", 
                        target.getFileName().toString(), member.url(), member.sha1() == null ? "" : member.sha1(),
                        member.sha1() == null || member.sha1().isBlank() ? Software.Checksum.NONE
                                : Software.Checksum.SHA1,
                        member.size(), 17, List.of(), false);
                try {
                    new Downloader().download(artifact, target.getParent(), bytes -> { });
                } catch (Downloader.ChecksumMismatchException e) {
                    throw new CoreException(CoreException.Kind.FAILED, e.getMessage(), e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CoreException(CoreException.Kind.FAILED, "the install was interrupted", e);
                }
                total += member.size() > 0 ? member.size() : 0L;
                if (members.size() <= 40 || total % (100L * 1024 * 1024) < (member.size() > 0 ? member.size() : 1)) {
                    progress.accept("  " + member.path());
                }
            }
            int applied = applyOverrides(plan, directory, replaceExistingFiles);
            progress.accept("  " + applied + " file" + (applied == 1 ? "" : "s")
                    + (bringsItsOwnLoader ? " unpacked from the server pack" : " applied from the pack overrides"));
            if (bringsItsOwnLoader) {
                adoptLaunchShape(core, installed, directory, progress);
            }
            core.forgetDiskUsage(instance.id());
            discard(plan);
            progress.accept("Modpack ready: " + plan.projectName() + " " + plan.versionName()
                    + ". Restart the server to load it.");
        } catch (CoreException e) {
            throw e;
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the pack could not be unpacked: " + e.getMessage(), e);
        }
    }

    private void requireRoom(Core core, Instance instance, Plan plan) throws CoreException {
        core.requireDiskRoom(instance, Math.max(plan.archiveSize(), 0), "installing the modpack");
    }

    /**
     * The files a pack wants on this server.
     *
     * <p>Modrinth says so per file ({@code env.server}); CurseForge says so per manifest entry
     * ({@code required}) and by the separate server pack an author may have published. What neither offers
     * is downloaded from its own URL, and a CurseForge file whose author turned API downloads off is named
     * instead of silently dropped - a modpack missing one mod is a server that does not start with no
     * explanation.
     */
    List<Member> members(Plan plan) throws IOException {
        if ("curseforge-files".equals(plan.format())) {
            // The archive *is* the server: there is nothing to resolve mod by mod.
            return List.of();
        }
        JsonObject document = entryJson(plan.archive(),
                "mrpack".equals(plan.format()) ? "modrinth.index.json" : "manifest.json")
                .orElseThrow(() -> new IOException("the pack's manifest disappeared from its own archive"));
        List<Member> members = new ArrayList<>();
        if ("mrpack".equals(plan.format())) {
            for (JsonElement element : document.has("files") ? document.getAsJsonArray("files") : new JsonArray()) {
                JsonObject file = element.getAsJsonObject();
                if (!serverSide(file)) {
                    continue;
                }
                String path = string(file, "path");
                JsonArray downloads = file.has("downloads") ? file.getAsJsonArray("downloads") : new JsonArray();
                if (path.isBlank() || downloads.isEmpty()) {
                    continue;
                }
                String sha1 = "";
                if (file.has("hashes") && file.getAsJsonObject("hashes").has("sha1")) {
                    sha1 = string(file.getAsJsonObject("hashes"), "sha1");
                }
                members.add(new Member(path, downloads.get(0).getAsString(), sha1,
                        file.has("fileSize") ? file.get("fileSize").getAsLong() : 0L, true));
            }
            return members;
        }
        for (JsonElement element : document.has("files") ? document.getAsJsonArray("files") : new JsonArray()) {
            JsonObject file = element.getAsJsonObject();
            boolean required = !file.has("required") || file.get("required").getAsBoolean();
            if (!required) {
                continue;
            }
            long projectId = file.has("projectID") ? file.get("projectID").getAsLong() : 0L;
            long fileId = file.has("fileID") ? file.get("fileID").getAsLong() : 0L;
            if (projectId <= 0 || fileId <= 0) {
                continue;
            }
            CurseForge.FileVersion resolved;
            try {
                resolved = curseForge.file(projectId, fileId).orElse(null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while resolving the pack's mods", e);
            }
            if (resolved == null) {
                throw new IOException("CurseForge could not resolve project " + projectId + " file " + fileId
                        + " from this pack's manifest");
            }
            if (resolved.url() == null || resolved.url().isBlank()) {
                throw new IOException("CurseForge does not offer a download for " + resolved.fileName()
                        + " (project " + projectId + "): its author has turned API downloads off, so it has to be"
                        + " added by hand");
            }
            members.add(new Member("mods/" + resolved.fileName(), resolved.url(), resolved.sha1(), resolved.size(),
                    true));
        }
        return members;
    }

    /**
     * Copies the folders a pack ships on top of its mods.
     *
     * <p>Modrinth's format has {@code overrides/} for both sides and {@code server-overrides/} for servers
     * only; CurseForge names its folder in the manifest (usually {@code overrides}). The server-specific one
     * is applied last, because that is the one written with a server in mind.
     */
    private int applyOverrides(Plan plan, Path directory, boolean replaceExisting) throws IOException {
        if ("curseforge-files".equals(plan.format())) {
            // Every file in the archive belongs in the server directory, including the ones that make it run.
            try (ZipFile zip = new ZipFile(plan.archive().toFile())) {
                return copyTree(zip, "", directory, replaceExisting);
            }
        }
        List<String> roots = new ArrayList<>();
        if ("mrpack".equals(plan.format())) {
            roots.add("overrides/");
            roots.add("server-overrides/");
        } else {
            roots.add(readOverridesFolder(plan.archive()));
        }
        int applied = 0;
        try (ZipFile zip = new ZipFile(plan.archive().toFile())) {
            for (String root : roots) {
                applied += copyTree(zip, root, directory, replaceExisting);
            }
        }
        return applied;
    }

    /**
     * Points a server that arrived with its own loader at what starts it.
     *
     * <p>A ready-made server pack already contains the loader and its libraries, so the launch shape is read
     * from what landed on disk - the arguments file a Forge or NeoForge installer writes, or the jar - the
     * same way a server that predates this core is read.
     */
    private static void adoptLaunchShape(Core core, Instance instance, Path directory, Consumer<String> progress)
            throws IOException, CoreException {
        String argsFile = Adoption.findArgumentsFile(directory);
        if (argsFile != null) {
            core.update(instance.id(), current -> current.withLaunch(LaunchMode.ARGS_FILE, argsFile));
            progress.accept("  started from " + argsFile);
            return;
        }
        String jar = Adoption.pickJar(directory, false);
        if (jar != null) {
            core.update(instance.id(), current -> current.withJar(jar).withLaunch(LaunchMode.JAR, ""));
            progress.accept("  started from " + jar);
            return;
        }
        // A pack that ships its loader as an installer - ATM10 does - has not installed it yet: the file in
        // the archive is what writes the arguments file, so it is run here, exactly as the catalogue's own
        // Forge and NeoForge installs run it.
        String installer = installerIn(directory);
        if (installer != null) {
            core.runPackInstaller(instance.id(), installer, progress);
        }
    }

    /** The loader installer a ready-made server pack carries, if it carries one. */
    static String installerIn(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            return entries.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                    .filter(name -> name.toLowerCase(java.util.Locale.ROOT).contains("installer"))
                    .findFirst()
                    .orElse(null);
        }
    }

    private String readOverridesFolder(Path archive) throws IOException {
        return entryJson(archive, "manifest.json")
                .map(manifest -> string(manifest, "overrides"))
                .filter(value -> !value.isBlank())
                .map(value -> value.endsWith("/") ? value : value + "/")
                .orElse("overrides/");
    }

    /**
     * Copies every entry under {@code root} in the archive into the server directory.
     *
     * <p>Two things this has to survive, because real packs contain both. An entry whose name is not a legal
     * file name on this host (a colon, a question mark - authors do ship those) is skipped and counted
     * instead of failing an install that is otherwise fine. And an archive that wraps everything in one
     * folder - which ready-made server packs often do - has that folder stripped: otherwise the server would
     * land one level too deep and nothing would find its mods.
     */
    private static int copyTree(ZipFile zip, String root, Path directory, boolean replaceExisting)
            throws IOException {
        List<String> names = new ArrayList<>();
        var all = zip.entries();
        while (all.hasMoreElements()) {
            ZipEntry entry = all.nextElement();
            if (!entry.isDirectory() && entry.getName().startsWith(root)) {
                names.add(entry.getName());
            }
        }
        String strip = commonWrapper(names, root);
        int copied = 0;
        int skipped = 0;
        String firstSkipped = null;
        for (String name : names) {
            String relative = name.substring(Math.min(name.length(), strip.length()));
            if (relative.isBlank()) {
                continue;
            }
            Path target;
            try {
                target = directory.resolve(relative).normalize();
            } catch (java.nio.file.InvalidPathException e) {
                // A name this host cannot hold, which is not a reason to lose the rest of the pack.
                skipped++;
                continue;
            }
            if (!target.startsWith(directory)) {
                skipped++;
                continue;
            }
            if (Files.exists(target) && !replaceExisting) {
                // On a server that already existed, the operator's file is not overwritten by a pack's default.
                continue;
            }
            try {
                Files.createDirectories(target.getParent());
                try (InputStream in = zip.getInputStream(zip.getEntry(name))) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (java.nio.file.InvalidPathException | IOException e) {
                // A name this host cannot hold - too long, or a character it does not allow. One such file
                // must not cost the operator the other 2,700.
                skipped++;
                if (firstSkipped == null) {
                    firstSkipped = name;
                }
                continue;
            }
            copied++;
        }
        if (skipped > 0) {
            System.out.println("[hydra] skipped " + skipped + " pack " + (skipped == 1 ? "file" : "files")
                    + " this host cannot write, starting with <" + firstSkipped + ">");
        }
        return copied;
    }

    /**
     * The folder every entry shares, when it is a wrapper rather than part of the server.
     *
     * <p>"mods/", "config/" and "libraries/" are the server; "ServerFiles-8.7/" is a wrapper around it.
     */
    static String commonWrapper(List<String> names, String root) {
        String candidate = null;
        for (String name : names) {
            int slash = name.indexOf('/');
            if (slash < 0) {
                return root;
            }
            String first = name.substring(0, slash + 1);
            if (candidate == null) {
                candidate = first;
            } else if (!candidate.equals(first)) {
                return root;
            }
        }
        if (candidate == null) {
            return root;
        }
        String folder = candidate.substring(0, candidate.length() - 1).toLowerCase(java.util.Locale.ROOT);
        for (String part : SERVER_FOLDERS) {
            if (folder.equals(part)) {
                return root;
            }
        }
        return candidate;
    }

    /** The folders a Minecraft server's own directory is made of. */
    private static final List<String> SERVER_FOLDERS = List.of("mods", "config", "libraries", "world",
            "plugins", "defaultconfigs", "kubejs", "serverconfig", "datapacks", "versions", "logs", "crash-reports");

    /** One JSON document inside a pack. */
    static Optional<JsonObject> entryJson(Path archive, String name) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) {
                return Optional.empty();
            }
            try (InputStream in = zip.getInputStream(entry)) {
                return Optional.of(JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                        .getAsJsonObject());
            }
        } catch (RuntimeException e) {
            throw new IOException(name + " in the pack could not be read: " + e.getMessage(), e);
        }
    }

    /** Forgets a pack archive once it is installed; a plan that never downloaded one has nothing to forget. */
    public void discard(Plan plan) {
        if (plan == null || plan.archive() == null) {
            return;
        }
        try {
            Files.deleteIfExists(plan.archive());
        } catch (IOException ignored) {
            // Keeping a stale archive is not worth failing an install that already succeeded.
        }
    }

    private static String string(JsonObject object, String field) {
        JsonElement value = object == null ? null : object.get(field);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}