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
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The newest release of this core, read from the repository it is published in.
 *
 * <p>A core that cannot say whether a newer one exists leaves an operator comparing version numbers by hand on
 * a page they have to remember. This asks GitHub instead, which is the same thing an operator would download,
 * and answers three questions: which version am I, which is the newest, and where is its jar.
 *
 * <p>GitHub's release API is asked first, because its answer carries the notes and the size; but that API
 * allows sixty requests an hour per address to anyone without a token, and a hosting provider's address is
 * shared by everybody on it. So when the API refuses, the same facts are read from the public release pages,
 * which have no such limit: {@code /releases/latest} redirects to the newest tag, and the tag's expanded asset
 * list names the jar and its digest. An update check that only works on an address nobody else uses is an
 * update check that never works.
 *
 * <p>The answer is remembered rather than fetched per request, because a panel that asks GitHub on every page
 * view is a panel that stops working when GitHub is slow. Nothing here is required for the core to run: an
 * update check that cannot reach the internet is a line in the log, never a broken panel.
 */
public final class Updates {

    /**
     * Where this core publishes itself: the release an operator would otherwise download by hand.
     */
    public static final String DEFAULT_REPOSITORY = "csgo228cheese-blip/hydra";

    private static final String API = "https://api.github.com/repos/";

    private static final String SITE = "https://github.com/";

    /** Reads a URL and answers its body. A seam, because a test has no internet. */
    public interface Fetcher {
        String fetch(String url) throws IOException, InterruptedException;
    }

    /**
     * The tag the repository's newest release carries, without the API.
     *
     * <p>On the real GitHub that is the redirect of {@code /releases/latest}: one request that answers with a
     * location instead of a page, and no rate limit to spend.
     */
    public interface LatestTag {
        String of(String repository) throws IOException, InterruptedException;

        /**
         * The public way to the newest tag: {@code /releases/latest} answers with a redirect, not a page, and
         * the tag is the last part of where it points. No API, so no quota to spend, and nothing to download.
         */
        static LatestTag overHttp() {
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(60))
                    .build();
            return repository -> {
                String address = SITE + repository + "/releases/latest";
                HttpRequest request = HttpRequest.newBuilder(URI.create(address))
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", "hydra-core")
                        .GET()
                        .build();
                HttpResponse<Void> response;
                try {
                    response = client.send(request, HttpResponse.BodyHandlers.discarding());
                } catch (java.net.http.HttpTimeoutException e) {
                    throw new IOException("GitHub did not answer in time", e);
                } catch (IOException e) {
                    throw new IOException("GitHub could not be reached: " + e.getMessage(), e);
                }
                if (response.statusCode() == 404) {
                    throw new IOException("that repository has no releases");
                }
                if (response.statusCode() / 100 != 3) {
                    throw new IOException("GitHub answered " + response.statusCode() + " for " + address);
                }
                String location = response.headers().firstValue("location").orElse("");
                int marker = location.indexOf("/releases/tag/");
                if (marker < 0) {
                    throw new IOException("GitHub's latest release page points nowhere: " + location);
                }
                return location.substring(marker + "/releases/tag/".length());
            };
        }
    }

    /** One downloadable file of a release. */
    public record Asset(String name, String url, long size, String sha256) {

        /** True when GitHub published a digest for it, which is what makes the download verifiable. */
        public boolean verifiable() {
            return sha256 != null && !sha256.isBlank();
        }
    }

    /** One release, as an operator would see it on GitHub. */
    public record Release(String tag, String version, String name, String notes, String publishedAt,
                          String htmlUrl, Asset asset) {
    }

    private final String repository;
    private final String current;
    private final Path directory;
    private final Fetcher fetcher;
    private final LatestTag latestTag;
    private volatile Release latest;
    private volatile String error;
    private volatile long checkedAt;

    /** A check against the real GitHub. */
    public Updates(String repository, String current, Path directory) {
        this(repository, current, directory, overHttp(), LatestTag.overHttp());
    }

    /** The same, with the internet replaced by the caller's fetcher. */
    public Updates(String repository, String current, Path directory, Fetcher fetcher) {
        this(repository, current, directory, fetcher, LatestTag.overHttp());
    }

    /** The same, with both the API and the release page replaced by the caller's seams. */
    public Updates(String repository, String current, Path directory, Fetcher fetcher, LatestTag latestTag) {
        this.repository = repository;
        this.current = current;
        this.directory = directory;
        this.fetcher = fetcher;
        this.latestTag = latestTag;
    }

    public String repository() {
        return repository;
    }

    /** The version this core runs. */
    public String current() {
        return current;
    }

    public Optional<Release> latest() {
        return Optional.ofNullable(latest);
    }

    /** Why the last check could not answer, or null when it answered. */
    public String error() {
        return error;
    }

    /** When the check last ran, in epoch milliseconds, or 0 when it never did. */
    public long checkedAt() {
        return checkedAt;
    }

    /**
     * Reads the newest release now, remembering what it found or why it could not.
     *
     * <p>It never throws: an update check is information, and information that cannot be fetched is reported
     * as such rather than turned into an exception the panel has to render as a failure.
     */
    public void checkNow() {
        checkedAt = System.currentTimeMillis();
        try {
            latest = readLatest();
            error = null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            latest = null;
            error = "the check was interrupted";
        } catch (IOException | RuntimeException e) {
            latest = null;
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    /**
     * The newest release: from the API when it answers, from the public release pages when it refuses.
     *
     * <p>The API is rate limited per address - sixty requests an hour for everybody behind one hosting
     * provider - and refuses with a message saying so; that refusal is not an answer about releases, so the
     * pages are asked instead before anything is reported as failed.
     */
    private Release readLatest() throws IOException, InterruptedException {
        try {
            return parse(fetcher.fetch(url()));
        } catch (IOException apiFailure) {
            try {
                return readFromPages();
            } catch (IOException pageFailure) {
                throw new IOException("the release page could not be read (" + pageFailure.getMessage()
                        + "), and the API check had failed before it (" + apiFailure.getMessage() + ")",
                        pageFailure);
            }
        }
    }

    /**
     * Reads the newest release from GitHub's public pages.
     *
     * <p>Two pages, neither of them the API: the latest release address redirects to the tag, and the tag's
     * expanded asset list names the jar and shows its digest. Both are what a browser shows an operator who
     * opens the releases page by hand.
     */
    private Release readFromPages() throws IOException, InterruptedException {
        String tag = latestTag.of(repository).trim();
        if (tag.isEmpty()) {
            throw new IOException("GitHub's newest release has no tag");
        }
        String version = versionOf(tag);
        String htmlUrl = SITE + repository + "/releases/tag/" + tag;
        return new Release(tag, version, "", "", "", htmlUrl, assetFromPage(tag));
    }

    /**
     * The jar of a release, from its expanded asset list, with the digest GitHub prints next to it.
     *
     * <p>A release whose page lists no jar is refused the same way the API's answer is: a release without a jar
     * is not a release this core can update to, and guessing a file name is not an update.
     */
    private Asset assetFromPage(String tag) throws IOException, InterruptedException {
        String page = fetcher.fetch(SITE + repository + "/releases/expanded_assets/" + tag);
        Asset asset = assetIn(page, tag);
        if (asset == null) {
            throw new IOException("release " + tag + " lists no jar on its download page");
        }
        return asset;
    }

    /**
     * Reads the jar out of the expanded asset list. Each asset is one list item holding its download link, its
     * name and its digest; a file that contains "hydra" wins over any other jar, the way the API's choice does.
     */
    static Asset assetIn(String page, String tag) {
        if (page == null || page.isEmpty()) {
            return null;
        }
        Asset anyJar = null;
        for (String item : page.split("<li")) {
            java.util.regex.Matcher link = java.util.regex.Pattern
                    .compile("href=\"([^\"]*/releases/download/[^\"]*\\.jar)\"").matcher(item);
            if (!link.find()) {
                continue;
            }
            String href = link.group(1).replace("&amp;", "&");
            String url = href.startsWith("http") ? href : SITE.substring(0, SITE.length() - 1) + href;
            if (!url.contains("/releases/download/" + tag + "/")) {
                continue;
            }
            String name = url.substring(url.lastIndexOf('/') + 1);
            java.util.regex.Matcher digest = java.util.regex.Pattern
                    .compile("sha256:([0-9a-fA-F]{64})").matcher(item);
            String sha256 = digest.find() ? digest.group(1) : "";
            Asset asset = new Asset(name, url, 0L, sha256);
            if (name.toLowerCase(Locale.ROOT).contains("hydra")) {
                return asset;
            }
            if (anyJar == null) {
                anyJar = asset;
            }
        }
        return anyJar;
    }

    /** Reads the newest release unless it was read recently enough. */
    public void checkIfStale(Duration maxAge) {
        if (System.currentTimeMillis() - checkedAt >= maxAge.toMillis()) {
            checkNow();
        }
    }

    /** The release to update to, when the newest release is newer than this core. */
    public Optional<Release> available() {
        Release held = latest;
        return held != null && newer(held) ? Optional.of(held) : Optional.empty();
    }

    /** True when that release is newer than the version this core runs. */
    public boolean newer(Release release) {
        return release != null && compare(release.version(), current) > 0;
    }

    /**
     * Downloads the release's jar into this core's directory and answers the file it wrote.
     *
     * <p>A download is verified against the digest GitHub publishes for the asset, so a truncated or replaced
     * jar is refused before it can become the process this core runs. When GitHub published no digest the
     * download is still over TLS, and the caller is told what arrived.
     */
    public Path download(Release release) throws IOException, InterruptedException {
        Asset asset = release.asset();
        if (asset == null) {
            throw new IOException("release " + release.tag() + " carries no jar");
        }
        Software software = new Software("github", "GitHub", release.version(), release.tag(), asset.name(),
                asset.url(), asset.verifiable() ? asset.sha256() : "",
                asset.verifiable() ? Software.Checksum.SHA256 : Software.Checksum.NONE,
                asset.size(), Runtime.version().feature(), List.of(), false);
        return new Downloader("hydra-core-update").download(software, directory);
    }

    /** The URL this check reads. */
    public String url() {
        return API + repository + "/releases/latest";
    }

    /**
     * Reads one release out of GitHub's answer.
     *
     * <p>The asset is the jar of the release, and a release without one is not a release this core can update
     * to: it is named rather than silently skipped.
     */
    static Release parse(String body) throws IOException {
        JsonObject json;
        try {
            json = JsonParser.parseString(body).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("GitHub's answer could not be read: " + e.getMessage(), e);
        }
        if (json.has("message") && !json.has("tag_name")) {
            throw new IOException("GitHub says: " + json.get("message").getAsString());
        }
        String tag = string(json, "tag_name");
        if (tag.isBlank()) {
            throw new IOException("the newest release has no tag");
        }
        Asset asset = asset(json);
        if (asset == null) {
            throw new IOException("release " + tag + " has no jar to download");
        }
        return new Release(tag, versionOf(tag), string(json, "name"), string(json, "body"),
                string(json, "published_at"), string(json, "html_url"), asset);
    }

    private static Asset asset(JsonObject release) {
        JsonElement assets = release.get("assets");
        if (assets == null || !assets.isJsonArray()) {
            return null;
        }
        JsonArray array = assets.getAsJsonArray();
        Asset named = null;
        Asset anyJar = null;
        for (JsonElement element : array) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject json = element.getAsJsonObject();
            String name = string(json, "name");
            if (!name.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            Asset asset = new Asset(name, string(json, "browser_download_url"), json.has("size")
                    ? json.get("size").getAsLong() : 0L, digest(json));
            if (name.toLowerCase(Locale.ROOT).contains("hydra")) {
                named = asset;
            } else if (anyJar == null) {
                anyJar = asset;
            }
        }
        return named != null ? named : anyJar;
    }

    /** GitHub publishes the asset's digest as {@code sha256:<hex>}. */
    private static String digest(JsonObject asset) {
        String digest = string(asset, "digest");
        if (digest.startsWith("sha256:")) {
            return digest.substring("sha256:".length()).trim();
        }
        return "";
    }

    private static String string(JsonObject json, String field) {
        JsonElement value = json.get(field);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    /** {@code v1.0.1} and {@code 1.0.1} name the same version. */
    static String versionOf(String tag) {
        String trimmed = tag.trim();
        return trimmed.startsWith("v") || trimmed.startsWith("V") ? trimmed.substring(1) : trimmed;
    }

    /**
     * Compares two dotted versions the way an operator reads them: numerically per part.
     *
     * <p>What matters is that 1.0.10 is newer than 1.0.9, which a string comparison gets wrong, and that a
     * version with a suffix ({@code 1.0.1-rc1}) does not accidentally look newer than the plain one.
     */
    static int compare(String left, String right) {
        String[] a = left.split("[.-]");
        String[] b = right.split("[.-]");
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            String one = i < a.length ? a[i] : "";
            String other = i < b.length ? b[i] : "";
            Integer oneNumber = number(one);
            Integer otherNumber = number(other);
            int compared;
            if (one.isEmpty() && other.isEmpty()) {
                compared = 0;
            } else if (oneNumber != null && otherNumber != null) {
                compared = Integer.compare(oneNumber, otherNumber);
            } else if (oneNumber == null && otherNumber != null) {
                // A missing part is zero, so 1.0 and 1.0.0 are the same version, and 1.0 is older than 1.0.1.
                compared = one.isEmpty() ? Integer.compare(0, otherNumber) : -1;
            } else if (oneNumber != null) {
                // A version part that is not a number sorts before one, so 1.0.1 is newer than 1.0.1-rc1.
                compared = 1;
            } else if (otherNumber != null) {
                compared = -1;
            } else if (one.isEmpty() != other.isEmpty()) {
                // The plain version is newer than the same version with a suffix: 1.0.1 beats 1.0.1-rc1.
                compared = one.isEmpty() ? 1 : -1;
            } else {
                compared = one.compareToIgnoreCase(other);
            }
            if (compared != 0) {
                return compared;
            }
        }
        return 0;
    }

    private static Integer number(String part) {
        if (part.isEmpty()) {
            return null;
        }
        for (int i = 0; i < part.length(); i++) {
            if (!Character.isDigit(part.charAt(i))) {
                return null;
            }
        }
        try {
            return Integer.valueOf(part);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The real GitHub: HTTPS, a timeout, and a user agent because GitHub wants one. */
    public static Fetcher overHttp() {
        HttpClient client = HttpClients.shared();
        return url -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "hydra-core")
                    .GET();
            if (url.startsWith(API)) {
                builder.header("Accept", "application/vnd.github+json")
                        .header("X-GitHub-Api-Version", "2022-11-28");
            }
            HttpResponse<String> response;
            try {
                response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            } catch (java.net.http.HttpTimeoutException e) {
                throw new IOException("GitHub did not answer in time", e);
            } catch (IOException e) {
                throw new IOException("GitHub could not be reached: " + e.getMessage(), e);
            }
            if (response.statusCode() == 404) {
                throw new IOException(url.startsWith(API) ? "that repository has no releases"
                        : "GitHub has no page at " + url);
            }
            if (response.statusCode() == 403 || response.statusCode() == 429) {
                throw new IOException("GitHub refused the check (rate limit?): " + response.body().trim());
            }
            if (response.statusCode() != 200) {
                throw new IOException("GitHub answered " + response.statusCode());
            }
            return response.body();
        };
    }
}
