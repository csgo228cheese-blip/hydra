package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import net.hydra.core.SubprocessRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The console socket, driven the way the interface drives it.
 *
 * <p>The interface keeps one socket for as long as a server page is open, which may be all day, and it does two
 * things a socket can easily get wrong: it asks for the resource numbers once and never again, and it replaces
 * its token when told to. A socket that only answers the first request froze the statistics panel after any
 * reconnection and then sat idle until something closed it; a socket that answered an expired token with a clean
 * close left the console on its spinner until the page was reloaded, because a clean close is the one close the
 * interface does not retry.
 */
@Timeout(120)
class ConsoleSocketTest {

    @Test
    void theNumbersKeepComingWithoutBeingAskedAgain(@TempDir Path root) throws Exception {
        try (PanelTestKit panel = start(root)) {
            panel.loginAsOwner();
            panel.createServer("probe");
            Inspector inspector = new Inspector();
            WebSocket socket = connect(socketUrl(panel, "probe"), inspector);

            auth(socket, token(panel, "probe", 900));
            inspector.await("auth success", 5_000);
            inspector.await("status", 5_000);
            // The interface asks for its numbers with `send stats` exactly once per socket object, and a
            // reconnection keeps the same object: everything after that has to be pushed.
            JsonObject stats = inspector.await("stats", 6_000);
            JsonObject numbers = JsonParser.parseString(stats.getAsJsonArray("args").get(0).getAsString())
                    .getAsJsonObject();
            assertTrue(numbers.has("uptime"), "the console's statistics block reads this object: " + numbers);
            assertEquals(0, inspector.closeCode, "the socket must still be open");
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void aTokenThatRunsOutIsAnnouncedAndReplacedOnTheSameSocket(@TempDir Path root) throws Exception {
        try (PanelTestKit panel = start(root)) {
            panel.loginAsOwner();
            panel.createServer("probe");
            Inspector inspector = new Inspector();
            WebSocket socket = connect(socketUrl(panel, "probe"), inspector);

            auth(socket, token(panel, "probe", 2));
            inspector.await("auth success", 5_000);
            inspector.await("token expiring", 5_000);
            inspector.await("token expired", 8_000);
            assertEquals(0, inspector.closeCode,
                    "a token that ran out is a token to replace, not a connection to end: " + inspector.names);

            auth(socket, token(panel, "probe", 900));
            inspector.await("auth success", 5_000);
            inspector.await("stats", 6_000);

            // One loop pushes one statistics frame per two seconds. Two loops - what a second pump started by
            // the re-authentication would be - send two of everything.
            int before = inspector.count("stats");
            Thread.sleep(5_000);
            int during = inspector.count("stats") - before;
            assertTrue(during >= 1 && during <= 4,
                    "after re-authenticating on the same socket exactly one loop may be pushing, not " + during);
            assertEquals(0, inspector.closeCode);
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void aTokenThatOnlyRanOutDoesNotEndTheConnection(@TempDir Path root) throws Exception {
        try (PanelTestKit panel = start(root)) {
            panel.loginAsOwner();
            panel.createServer("probe");
            Inspector inspector = new Inspector();
            WebSocket socket = connect(socketUrl(panel, "probe"), inspector);

            auth(socket, token(panel, "probe", -60));
            inspector.await("token expired", 5_000);
            Thread.sleep(500);
            assertEquals(0, inspector.closeCode,
                    "the interface answers `token expired` by fetching a new token: closing is the one answer "
                            + "it cannot recover from");
            assertFalse(inspector.names.contains("auth success"), "an expired token is not a session: "
                    + inspector.names);
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void aTokenWeDidNotSignIsNotAConsole(@TempDir Path root) throws Exception {
        try (PanelTestKit panel = start(root)) {
            panel.loginAsOwner();
            panel.createServer("probe");
            Inspector inspector = new Inspector();
            WebSocket socket = connect(socketUrl(panel, "probe"), inspector);

            auth(socket, token(panel, "probe", 900) + "x");
            inspector.await("jwt error", 5_000);
            assertFalse(inspector.names.contains("auth success"), "a forged token must never authenticate: "
                    + inspector.names);
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    private static PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root,
                (instance, directory) -> new SubprocessRuntime(instance, directory, List::of));
    }

    private static String socketUrl(PanelTestKit panel, String id) throws Exception {
        return panel.json(panel.get("/api/client/servers/" + id + "/websocket")).getAsJsonObject("data")
                .get("socket").getAsString();
    }

    /** A token signed the way the panel signs one, with an expiry this test chooses. */
    private static String token(PanelTestKit panel, String id, long secondsFromNow) throws Exception {
        JsonObject claims = new JsonObject();
        claims.addProperty("server_uuid", id);
        claims.addProperty("user_uuid", panel.users().byUsername(PanelTestKit.OWNER).orElseThrow().id());
        claims.addProperty("is_admin", true);
        claims.add("permissions", new JsonArray());
        claims.addProperty("exp", (System.currentTimeMillis() + secondsFromNow * 1000L) / 1000L);
        return Jwt.sign(PanelTestKit.SECRET, claims);
    }

    private static WebSocket connect(String url, Inspector inspector) throws Exception {
        return HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(url), inspector)
                .get(10, TimeUnit.SECONDS);
    }

    private static void auth(WebSocket socket, String token) throws Exception {
        JsonObject frame = new JsonObject();
        frame.addProperty("event", "auth");
        JsonArray args = new JsonArray();
        args.add(token);
        frame.add("args", args);
        socket.sendText(frame.toString(), true).get(5, TimeUnit.SECONDS);
    }

    /** Every frame the socket received, in order, so a test can ask both "did it arrive" and "did it never". */
    private static final class Inspector implements WebSocket.Listener {

        private final BlockingQueue<JsonObject> frames = new LinkedBlockingQueue<>();
        private final List<String> names = Collections.synchronizedList(new ArrayList<>());
        private final StringBuilder partial = new StringBuilder();
        private volatile int closeCode;
        private volatile String failure;

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                try {
                    JsonObject frame = JsonParser.parseString(partial.toString()).getAsJsonObject();
                    names.add(frame.get("event").getAsString());
                    frames.add(frame);
                } catch (RuntimeException e) {
                    failure = "a frame was not JSON: " + partial;
                }
                partial.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
            closeCode = statusCode;
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            closeCode = -1;
            failure = String.valueOf(error);
        }

        JsonObject await(String event, long millis) throws InterruptedException {
            long deadline = System.currentTimeMillis() + millis;
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    break;
                }
                JsonObject frame = frames.poll(left, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    break;
                }
                if (event.equals(frame.get("event").getAsString())) {
                    return frame;
                }
            }
            throw new AssertionError("no <" + event + "> frame within " + millis + " ms; the socket saw " + names
                    + " and ended with code " + closeCode + (failure == null ? "" : " (" + failure + ")"));
        }

        int count(String event) {
            synchronized (names) {
                return (int) names.stream().filter(event::equals).count();
            }
        }
    }
}