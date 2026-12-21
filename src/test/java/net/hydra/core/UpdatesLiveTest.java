package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real GitHub, without the API: the update check has to work from an address whose API quota is spent.
 *
 * <p>Runs only with the live group: it asks github.com.
 */
@Tag("live")
class UpdatesLiveTest {

    @Test
    void thePublicReleasePagesCarryTheNewestReleaseAndItsDigest(@TempDir Path dir) throws Exception {
        Updates.Fetcher http = Updates.overHttp();
        Updates check = new Updates(Updates.DEFAULT_REPOSITORY, "1.0.0", dir, url -> {
            if (url.startsWith("https://api.github.com/")) {
                throw new IOException("GitHub refused the check (rate limit?): simulated");
            }
            return http.fetch(url);
        }, Updates.LatestTag.overHttp());

        check.checkNow();

        assertNull(check.error(), check.error());
        Updates.Release release = check.latest().orElseThrow();
        assertNotNull(release.tag());
        assertTrue(release.tag().startsWith("v"), release.tag());
        assertTrue(release.asset().name().endsWith(".jar"), release.asset().name());
        assertTrue(release.asset().url().startsWith("https://github.com/"), release.asset().url());
        assertTrue(release.asset().verifiable(), "the digest comes from the release page: " + release.asset());
        assertTrue(check.available().isPresent(), "1.0.0 is older than whatever is published");
    }
}
