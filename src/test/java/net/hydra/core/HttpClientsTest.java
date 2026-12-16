package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.http.HttpClient;
import org.junit.jupiter.api.Test;

/**
 * One HTTP client, not one per thing that fetches something.
 *
 * <p>Each client of its own is a selector thread and a connection pool, and this core has nine things that fetch.
 * On an idle panel seven of those selectors were measured still alive, doing nothing.
 */
class HttpClientsTest {

    @Test
    void everythingFetchesThroughOneClient() {
        HttpClients.forget();

        HttpClient first = HttpClients.shared();
        HttpClient second = HttpClients.shared();

        assertSame(first, second, "a second caller must not get a second selector thread");
        HttpClients.forget();
    }

    @Test
    void forgettingItBuildsAnother() {
        HttpClients.forget();
        HttpClient first = HttpClients.shared();

        HttpClients.forget();
        HttpClient second = HttpClients.shared();

        assertNotSame(first, second);
        HttpClients.forget();
    }
}