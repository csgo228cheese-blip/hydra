package net.hydra.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The JVM each child server runs on.
 *
 * <p>A host gives the core exactly one Java version - whatever its egg was built with - and a Minecraft
 * server is not that flexible: 1.12 needs 8, 1.17 needs 17, 1.20.5 and newer need 21, and a modded
 * server is often worse. So the versions that matter are fetched as **portable JREs into the volume**,
 * under {@code runtime/jre/<major>/}, checksum verified, and every child and every installer is given the
 * one its own configuration asks for.
 *
 * <p>Resolution order is: what is already provisioned, then the host's own JVM when its major version is
 * the one asked for (so the common case costs nothing), then a download from Adoptium.
 */
public final class JavaRuntimes {

    /** How the catalogue of JREs is reached. Injected so tests never touch the network. */
    public interface Fetcher {
        String get(String url) throws IOException, InterruptedException;
    }

    /** One downloadable JRE. */
    public record Build(String majorVersion, String releaseName, String fileName, String url, String sha256,
                        long size, String archiveType) {
    }

    /** What a caller gets back: the executable, and where it came from. */
    public record Resolved(Path executable, String origin) {
    }

    private static final String ADOPTIUM = "https://api.adoptium.net/v3/assets/latest";

    /**
     * The versions this core provisions: the LTS lines a Minecraft server can need, or that the core this
     * one replaces could have recorded (its own list was 8, 11, 17, 21, 25).
     *
     * <p>The non-LTS lines are deliberately absent. No Minecraft version ever required 22, 23 or 24, so
     * naming them as supported would be a claim about this core that is not true. A value outside this
     * list is refused where it enters - at the startup screen, at adoption - and never silently swapped
     * for another one while a server is starting.
     */
    public static final List<String> SUPPORTED = List.of("8", "11", "17", "21", "25");

    /** True when this core can run (or fetch) that Java version. */
    public static boolean isSupported(String majorVersion) {
        return SUPPORTED.contains(clean(majorVersion));
    }

    private final Path root;
    private final Fetcher fetcher;
    private final Map<String, Resolved> resolved = new ConcurrentHashMap<>();
    /** One monitor per Java version, so a version is downloaded once however many callers ask at once. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public JavaRuntimes(Path volumeRoot, Fetcher fetcher) {
        this.root = volumeRoot.toAbsolutePath().normalize();
        this.fetcher = fetcher;
    }

    /** The live catalogue: Adoptium, which needs no key and publishes a checksum for every build. */
    public static JavaRuntimes overHttp(Path volumeRoot) {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        return new JavaRuntimes(volumeRoot, url -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "hydra-core")
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Adoptium answered " + response.statusCode() + " for " + url);
            }
            return response.body();
        });
    }

    public Path volumeRoot() {
        return root;
    }

    /** Where a provisioned JVM lives. */
    public Path directoryFor(String majorVersion) {
        return root.resolve("runtime").resolve("jre").resolve(clean(majorVersion));
    }

    /**
     * The JVM a server asking for {@code majorVersion} should run on, downloading one when the host does
     * not have it.
     *
     * @throws IOException when the version is not one we provision, or the download or unpacking failed
     */
    public Resolved executableFor(String majorVersion) throws IOException {
        String major = clean(majorVersion);
        if (!isSupported(major)) {
            throw new IOException(refusal(majorVersion));
        }
        Resolved already = known(major);
        if (already != null) {
            return already;
        }
        // One download per version, not one per caller. The interface asks for the same JVM from several
        // requests at once, and each of them fetching 50 MB is wasteful at best.
        synchronized (locks.computeIfAbsent(major, key -> new Object())) {
            Resolved raced = known(major);
            if (raced != null) {
                return raced;
            }
            Resolved downloaded = provision(major);
            resolved.put(major, downloaded);
            return downloaded;
        }
    }

    /**
     * The JVM for a version when it is already here, or null.
     *
     * <p>For callers that only *show* what will be used: printing the command line on a screen must not
     * start a fifty-megabyte download as a side effect of somebody opening a page.
     */
    public Resolved existingFor(String majorVersion) {
        String major = clean(majorVersion);
        return isSupported(major) ? known(major) : null;
    }

    /** What is already usable for that version, without fetching anything. */
    private Resolved known(String major) {
        Resolved already = resolved.get(major);
        if (already != null && Files.isExecutable(already.executable())) {
            return already;
        }
        Path provisioned = findExecutable(directoryFor(major));
        if (provisioned != null) {
            Resolved found = new Resolved(provisioned, "provisioned earlier");
            resolved.put(major, found);
            return found;
        }
        if (major.equals(hostMajor())) {
            Resolved host = new Resolved(hostJava(), "the JVM this core is running on");
            resolved.put(major, host);
            return host;
        }
        return null;
    }

    /** The build Adoptium currently offers for this host, or empty when it offers none. */
    public Optional<Build> available(String majorVersion) throws IOException, InterruptedException {
        String os = isWindows() ? "windows" : "linux";
        String version = clean(majorVersion);
        String url = ADOPTIUM + "/" + version
                + "/hotspot?architecture=" + ("aarch64".equals(hostArchitecture()) ? "aarch64" : "x64")
                + "&image_type=jre&os=" + os + "&vendor=eclipse";
        JsonArray assets = JsonParser.parseString(fetcher.get(url)).getAsJsonArray();
        if (assets.isEmpty()) {
            return Optional.empty();
        }
        JsonObject asset = assets.get(0).getAsJsonObject();
        JsonObject packageInfo = asset.getAsJsonObject("binary").getAsJsonObject("package");
        String name = packageInfo.get("name").getAsString();
        return Optional.of(new Build(
                version,
                asset.has("release_name") ? asset.get("release_name").getAsString() : name,
                name,
                packageInfo.get("link").getAsString(),
                packageInfo.has("checksum") ? packageInfo.get("checksum").getAsString() : "",
                packageInfo.has("size") ? packageInfo.get("size").getAsLong() : 0L,
                name.endsWith(".zip") ? "zip" : "tar.gz"));
    }

    /**
     * Downloads one JRE into the volume and unpacks it.
     *
     * @param onProgress told how many bytes have arrived, for a console the operator is watching
     */
    public Resolved provision(String majorVersion, java.util.function.LongConsumer onProgress) throws IOException {
        String major = clean(majorVersion);
        if (!isSupported(major)) {
            throw new IOException(refusal(majorVersion));
        }
        Build build;
        try {
            build = available(major)
                    .orElseThrow(() -> new IOException("no JRE " + major + " is published for "
                            + (isWindows() ? "windows" : "linux") + " " + hostArchitecture()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while asking Adoptium for Java " + major, e);
        }
        Path target = directoryFor(major);
        Path archive = root.resolve("runtime").resolve("jre").resolve(build.fileName());
        try {
            Files.createDirectories(target.getParent());
            Software download = new Software("adoptium", "Java " + major, build.releaseName(), major,
                    build.fileName(), build.url(), build.sha256,
                    build.sha256().isBlank() ? Software.Checksum.NONE : Software.Checksum.SHA256,
                    build.size(), 0, List.of(), false);
            new Downloader().download(download, target.getParent(), onProgress == null ? bytes -> { } : onProgress);
            unpack(archive, target, build.archiveType());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while fetching Java " + major, e);
        } catch (IOException e) {
            // Half a JVM is worse than none: a next start must not believe it is provisioned.
            deleteQuietly(target);
            throw e;
        } finally {
            deleteQuietly(archive);
        }
        Path executable = findExecutable(target);
        if (executable == null) {
            deleteQuietly(target);
            throw new IOException("the Java " + major + " archive did not contain a usable JVM");
        }
        makeExecutable(executable, major);
        return new Resolved(executable, "downloaded from Adoptium (" + build.releaseName() + ")");
    }

    private Resolved provision(String majorVersion) throws IOException {
        return provision(majorVersion, null);
    }

    private void unpack(Path archive, Path target, String archiveType) throws IOException {
        if ("zip".equals(archiveType)) {
            ZipArchives.extract(archive, target);
            return;
        }
        TarGz.extract(archive, target);
    }

    /**
     * The executable inside a provisioned directory, whatever the vendor called the folder. A zip loses the
     * permission bits that a tar carries, so the file is found by name and name alone - and made runnable
     * by {@link #makeExecutable(Path, String)} rather than being rejected for a missing bit.
     */
    private static Path findExecutable(Path directory) {
        String name = isWindows() ? "java.exe" : "java";
        if (!Files.isDirectory(directory)) {
            return null;
        }
        try (java.util.stream.Stream<Path> files = Files.walk(directory, 4)) {
            return files.filter(Files::isRegularFile)
                    .filter(candidate -> name.equals(String.valueOf(candidate.getFileName())))
                    .filter(candidate -> candidate.getParent() != null
                            && "bin".equals(String.valueOf(candidate.getParent().getFileName())))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** Makes sure the JVM can actually be run, and says so plainly when it cannot. */
    private static void makeExecutable(Path executable, String majorVersion) throws IOException {
        if (Files.isExecutable(executable)) {
            return;
        }
        try {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions =
                    new java.util.LinkedHashSet<>(Files.getPosixFilePermissions(executable));
            permissions.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            permissions.add(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE);
            permissions.add(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(executable, permissions);
        } catch (IOException | UnsupportedOperationException e) {
            throw new IOException("the Java " + majorVersion + " binary at " + executable
                    + " cannot be run: " + e.getMessage(), e);
        }
        if (!Files.isExecutable(executable)) {
            throw new IOException("the Java " + majorVersion + " binary at " + executable + " is not executable");
        }
    }

    /** The major version of the JVM this core is running on: 8, 17, 21, 25. */
    public static String hostMajor() {
        String version = System.getProperty("java.version", "");
        return majorOf(version);
    }

    /** {@code 1.8.0_412} is 8, {@code 25.0.5.1} is 25, {@code 17.0.2} is 17. */
    static String majorOf(String version) {
        if (version == null || version.isBlank()) {
            return "";
        }
        String clean = version.trim();
        if (clean.startsWith("1.")) {
            int end = clean.indexOf('.', 2);
            return end < 0 ? clean.substring(2) : clean.substring(2, end);
        }
        int end = clean.indexOf('.');
        return end < 0 ? clean : clean.substring(0, end);
    }

    private static Path hostJava() {
        String home = System.getProperty("java.home", "");
        Path bin = Path.of(home).resolve("bin");
        return isWindows() ? bin.resolve("java.exe") : bin.resolve("java");
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static String hostArchitecture() {
        return System.getProperty("os.arch", "x86_64").toLowerCase(Locale.ROOT);
    }

    private static String clean(String majorVersion) {
        return majorVersion == null ? "" : majorVersion.trim();
    }

    /** What a caller sees when it asks for a Java version this core does not provide. */
    public static String refusal(String majorVersion) {
        return "this core provisions Java " + String.join(", ", SUPPORTED) + ", not <" + majorVersion + ">";
    }

    private static void deleteQuietly(Path path) {
        try {
            FileTree.deleteRecursively(path);
        } catch (IOException | IllegalArgumentException ignored) {
            // Best effort: the next run finds whatever survived and replaces it.
        }
    }

}