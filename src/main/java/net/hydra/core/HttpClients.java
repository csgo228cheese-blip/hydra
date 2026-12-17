package net.hydra.core;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One HTTP client for everything this core fetches.
 *
 * <p>Every {@link HttpClient} of its own starts a selector thread and keeps its own connection pool, and this core
 * fetches from nine places: software catalogues, the marketplace, CurseForge, modpacks, Java runtimes, the MariaDB
 * archive, address detection, downloads and its own releases. Nine clients meant nine selector threads and nine
 * pools, all idle at once, and seven of them were measured still alive on an idle panel.
 *
 * <p>They share connections, DNS answers and TLS state anyway, so there is one, built the first time something
 * needs it. Timeouts stay per request, where the caller knows what it is fetching; the client only bounds how long
 * a connection attempt may take and follows the redirects that release downloads and archive mirrors need.
 */
public final class HttpClients {

    private static final AtomicReference<HttpClient> SHARED = new AtomicReference<>();

    private HttpClients() {
    }

    /** The client everything shares. */
    public static HttpClient shared() {
        HttpClient client = SHARED.get();
        if (client != null) {
            return client;
        }
        HttpClient built = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                // A minute for a connection, because a container's link can be slow enough that twenty seconds is
                // not enough to reach GitHub at all - which is what "HTTP connect timed out" is. A caller that will
                // not wait that long says so with its own request timeout, and those are all shorter than this.
                .connectTimeout(Duration.ofSeconds(60))
                .build();
        // Two threads that need it at once must not each keep one: the loser's client is collected.
        return SHARED.compareAndSet(null, built) ? built : SHARED.get();
    }

    /** For a test that wants a fresh one. Nothing else should call this. */
    public static void forget() {
        SHARED.set(null);
    }
}