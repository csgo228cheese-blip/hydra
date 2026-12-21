package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Reading the newest release of this core out of GitHub's answer, and deciding whether it is newer than the
 * version that is running.
 *
 * <p>The numbers matter more than they look: 1.0.10 is newer than 1.0.9, which a string comparison gets wrong,
 * and 1.0.1 is newer than 1.0.1-rc1, which a careless comparison gets backwards. Getting either wrong means
 * telling an operator that no update exists when one does, or that one exists when none does.
 */
class UpdatesTest {

    private static final String RELEASE = "{\"tag_name\":\"v1.2.0\",\"name\":\"HYDRA Core 1.2.0\","
            + "\"body\":\"  what changed\\n\",\"published_at\":\"2026-12-15T10:00:00Z\","
            + "\"html_url\":\"https://github.com/someone/hydra/releases/tag/v1.2.0\",\"assets\":["
            + "{\"name\":\"notes.txt\",\"browser_download_url\":\"https://example.invalid/notes.txt\",\"size\":10},"
            + "{\"name\":\"hydra-core-1.2.0.jar\",\"browser_download_url\":\"https://example.invalid/hydra.jar\","
            + "\"size\":9754773,\"digest\":\"sha256:C0FFEE\"}]}";

    private Updates updates(Path dir, String current, String answer) {
        return new Updates("someone/hydra", current, dir, url -> answer);
    }

    @Test
    void aReleaseIsReadWithItsJarAndItsDigest(@TempDir Path dir) throws Exception {
        Updates check = updates(dir, "1.1.0", RELEASE);

        check.checkNow();

        Updates.Release release = check.latest().orElseThrow();
        assertEquals("v1.2.0", release.tag());
        assertEquals("1.2.0", release.version());
        assertEquals("HYDRA Core 1.2.0", release.name());
        assertEquals("https://example.invalid/hydra.jar", release.asset().url());
        assertEquals(9754773L, release.asset().size());
        // GitHub writes the digest as sha256:<hex>, and only the hex is useful to the downloader.
        assertEquals("C0FFEE", release.asset().sha256());
        assertTrue(release.asset().verifiable());
        assertTrue(check.newer(release), "1.2.0 is newer than 1.1.0");
        assertTrue(check.available().isPresent());
    }

    @Test
    void theJarIsChosenOverOtherFilesAndNotTheOtherWayRound(@TempDir Path dir) throws Exception {
        // The notes file comes first in the answer and is not a jar; a second jar is not the name we publish.
        String answer = "{\"tag_name\":\"v2.0.0\",\"assets\":["
                + "{\"name\":\"assets.zip\",\"browser_download_url\":\"https://example.invalid/a.zip\"},"
                + "{\"name\":\"other-2.0.0.jar\",\"browser_download_url\":\"https://example.invalid/other.jar\"},"
                + "{\"name\":\"hydra-core-2.0.0.jar\",\"browser_download_url\":\"https://example.invalid/hydra.jar\"}]}";

        Updates.Release release = Updates.parse(answer);

        assertEquals("hydra-core-2.0.0.jar", release.asset().name());
    }

    @Test
    void aReleaseWithoutAJarSaysSoInsteadOfSilentlyUpdatingToNothing(@TempDir Path dir) {
        String answer = "{\"tag_name\":\"v2.0.0\",\"assets\":[{\"name\":\"notes.txt\",\"size\":1}]}";

        IOException failure = assertThrows(IOException.class, () -> Updates.parse(answer));

        assertTrue(failure.getMessage().contains("v2.0.0"), failure.getMessage());
    }

    @Test
    void anAnswerThatIsNotAReleaseIsReportedWithGitHubsOwnWords(@TempDir Path dir) throws Exception {
        Updates check = new Updates("someone/hydra", "1.0.0", dir,
                url -> "{\"message\":\"Not Found\"}",
                repository -> {
                    throw new IOException("GitHub has no page at " + repository);
                });

        check.checkNow();

        assertTrue(check.latest().isEmpty());
        assertTrue(check.error().contains("Not Found"), check.error());
    }

    @Test
    void aRepositoryWithNoReleasesLeavesTheVersionRunning(@TempDir Path dir) throws Exception {
        Updates check = new Updates("someone/hydra", "1.0.0", dir, url -> {
            throw new IOException("that repository has no releases");
        }, repository -> {
            throw new IOException("that repository has no releases");
        });

        check.checkNow();

        assertTrue(check.latest().isEmpty());
        assertTrue(check.error().contains("no releases"), check.error());
        assertTrue(check.available().isEmpty(), "nothing to update to");
        assertTrue(check.checkedAt() > 0);
    }

    /**
     * The API's sixty requests an hour are shared by everyone behind one address, so a refusal there is not an
     * answer about releases: the public pages carry the same tag, jar and digest without a quota.
     */
    @Test
    void aRefusedApiFallsBackToThePublicReleasePages(@TempDir Path dir) throws Exception {
        String digest = "AB".repeat(32);
        String page = "<ul><li class=\"Box-row\"><a href=\"/someone/hydra/releases/download/v1.3.0/"
                + "hydra-core-1.3.0.jar\"><span>hydra-core-1.3.0.jar</span></a>"
                + "<span>sha256:" + digest + "</span></li></ul>";
        java.util.List<String> asked = new java.util.ArrayList<>();
        Updates check = new Updates("someone/hydra", "1.2.0", dir, url -> {
            asked.add(url);
            if (url.startsWith("https://api.github.com/")) {
                throw new IOException("GitHub refused the check (rate limit?): "
                        + "{\"message\":\"API rate limit exceeded\"}");
            }
            if (url.equals("https://github.com/someone/hydra/releases/expanded_assets/v1.3.0")) {
                return page;
            }
            throw new IOException("unexpected " + url);
        }, repository -> "v1.3.0");

        check.checkNow();

        assertNull(check.error(), check.error());
        Updates.Release release = check.latest().orElseThrow();
        assertEquals("v1.3.0", release.tag());
        assertEquals("1.3.0", release.version());
        assertEquals("hydra-core-1.3.0.jar", release.asset().name());
        assertEquals("https://github.com/someone/hydra/releases/download/v1.3.0/hydra-core-1.3.0.jar",
                release.asset().url());
        assertEquals(digest, release.asset().sha256(), "the digest is on the release page too");
        assertTrue(release.asset().verifiable());
        assertTrue(check.available().isPresent(), "1.3.0 is newer than 1.2.0");
        assertTrue(asked.get(0).startsWith("https://api.github.com/"), asked.toString());
    }

    @Test
    void whenThePagesFailTooTheErrorNamesBoth(@TempDir Path dir) throws Exception {
        Updates check = new Updates("someone/hydra", "1.2.0", dir,
                url -> {
                    throw new IOException("GitHub refused the check (rate limit?)");
                },
                repository -> {
                    throw new IOException("GitHub has no page at " + repository);
                });

        check.checkNow();

        assertTrue(check.latest().isEmpty());
        assertTrue(check.error().contains("release page"), check.error());
        assertTrue(check.error().contains("rate limit"), check.error());
    }

    @Test
    void theAssetPageIsReadForTheJarWithItsDigest() {
        String digest = "CD".repeat(32);
        String page = "<ul>"
                + "<li><a href=\"/o/r/releases/download/v2.0.0/notes.txt\">notes</a></li>"
                + "<li><a href=\"/o/r/releases/download/v2.0.0/other-2.0.0.jar\">other</a></li>"
                + "<li><a href=\"/o/r/releases/download/v2.0.0/hydra-core-2.0.0.jar\">hydra</a>"
                + "<span>sha256:" + digest + "</span></li>"
                + "<li><a href=\"/o/r/releases/download/v1.9.0/hydra-core-1.9.0.jar\">old</a></li>"
                + "</ul>";

        Updates.Asset asset = Updates.assetIn(page, "v2.0.0");

        assertEquals("hydra-core-2.0.0.jar", asset.name());
        assertEquals("https://github.com/o/r/releases/download/v2.0.0/hydra-core-2.0.0.jar", asset.url());
        assertEquals(digest, asset.sha256());
    }

    @Test
    void aCheckThatRanRecentlyIsNotAskedAgain(@TempDir Path dir) {
        AtomicInteger fetches = new AtomicInteger();
        Updates check = new Updates("someone/hydra", "1.0.0", dir, url -> {
            fetches.incrementAndGet();
            return RELEASE;
        });

        check.checkIfStale(Duration.ofMinutes(10));
        check.checkIfStale(Duration.ofMinutes(10));

        assertEquals(1, fetches.get(), "a reloaded screen must not be a request to GitHub");
    }

    @Test
    void theVersionThatIsRunningIsNotAnUpdate(@TempDir Path dir) throws Exception {
        Updates check = updates(dir, "1.2.0", RELEASE);

        check.checkNow();

        assertFalse(check.newer(check.latest().orElseThrow()));
        assertTrue(check.available().isEmpty());
    }

    @Test
    void versionsAreComparedAsNumbersAndNotAsText() {
        assertTrue(Updates.compare("1.0.10", "1.0.9") > 0, "1.0.10 is newer than 1.0.9");
        assertTrue(Updates.compare("1.0.9", "1.0.10") < 0);
        assertEquals(0, Updates.compare("1.0.1", "1.0.1"));
        assertTrue(Updates.compare("1.0.1", "1.0.1-rc1") > 0, "the plain release is newer than its candidate");
        assertTrue(Updates.compare("1.0", "1.0.1") < 0, "a missing part is zero");
        assertEquals(0, Updates.compare("1.0", "1.0.0"));
        assertTrue(Updates.compare("2.0.0", "10.0.0") < 0);
    }

    @Test
    void aTagIsAVersionWithOrWithoutTheV() {
        assertEquals("1.0.1", Updates.versionOf("v1.0.1"));
        assertEquals("1.0.1", Updates.versionOf("1.0.1"));
        assertEquals("1.0.1", Updates.versionOf(" v1.0.1 "));
    }

    @Test
    void aDownloadIsRefusedWhenTheReleaseCarriesNoJar(@TempDir Path dir) {
        Updates check = updates(dir, "1.0.0", RELEASE);
        Updates.Release noJar = new Updates.Release("v2.0.0", "2.0.0", "no jar", "", "", "", null);

        IOException failure = assertThrows(IOException.class, () -> check.download(noJar));

        assertTrue(failure.getMessage().contains("no jar"), failure.getMessage());
    }

    @Test
    void theCheckReadsTheRepositoryItWasGiven() {
        Updates check = new Updates("someone/hydra", "1.0.0", Path.of("."), url -> RELEASE);

        assertEquals("https://api.github.com/repos/someone/hydra/releases/latest", check.url());
        assertEquals(Optional.of("someone/hydra"), Optional.of(check.repository()));
        assertEquals("1.0.0", check.current());
    }
}