package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import net.hydra.core.ActivityLog;
import net.hydra.core.Authorizer;
import net.hydra.core.Backups;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.Core;
import net.hydra.core.CoreConfig;
import net.hydra.core.GrantStore;
import net.hydra.core.Instance;
import net.hydra.core.InviteStore;
import net.hydra.core.PanelTokens;
import net.hydra.core.Permission;
import net.hydra.core.SubprocessRuntime;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The screens behind the server icon: its details, its power buttons, its graphs and its console.
 *
 * <p>The console test is a real websocket against a real child process that echoes what it is told,
 * so "the console works" means the frame came back from the process, not that a string was built.
 */
class ServerScreensTest {

    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes();
    private static final String OWNER = "operator";
    private static final String PASSWORD = "a password from the config";

    private Fixture panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private record Fixture(Core core, UserStore users, GrantStore grants, PanelServer server, HttpClient http,
                           String base) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
            core.close();
        }

        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, String json) throws Exception {
            return send("POST", path, json);
        }

        HttpResponse<String> put(String path, String json) throws Exception {
            return send("PUT", path, json);
        }

        private HttpResponse<String> send(String method, String path, String json) throws Exception {
            String csrf = csrf();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                    .header("Content-Type", "application/json")
                    .header("X-XSRF-TOKEN", csrf)
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        String csrf() {
            return http.cookieHandler()
                    .map(handler -> ((CookieManager) handler).getCookieStore().getCookies())
                    .orElse(List.of()).stream()
                    .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                    .map(java.net.HttpCookie::getValue).findFirst().orElse("");
        }

        void login(String user, String password) throws Exception {
            get("/sanctum/csrf-cookie");
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + "/auth/login"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"user\":\"" + user + "\",\"password\":\"" + password + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
        }

        JsonObject json(HttpResponse<String> response) {
            return JsonParser.parseString(response.body()).getAsJsonObject();
        }

        /** Polls the resources endpoint until the state settles, because start/stop is asynchronous. */
        String awaitState(String id, String expected) throws Exception {
            long deadline = System.currentTimeMillis() + 15_000;
            String last = "";
            while (System.currentTimeMillis() < deadline) {
                String state = json(get("/api/client/servers/" + id + "/resources"))
                        .getAsJsonObject("attributes").get("current_state").getAsString();
                last = state;
                if (expected.equals(state)) {
                    return state;
                }
                Thread.sleep(50);
            }
            throw new AssertionError("server " + id + " never reached <" + expected + ">, last was <" + last + ">");
        }

        /** Opens the console socket the way the interface does: connect, then authenticate. */
        Console connect(String id, String token) throws Exception {
            String socket = json(get("/api/client/servers/" + id + "/websocket"))
                    .getAsJsonObject("data").get("socket").getAsString();
            Collector collector = new Collector();
            WebSocket socketClient = http.newWebSocketBuilder()
                    .buildAsync(URI.create(socket), collector)
                    .get(10, TimeUnit.SECONDS);
            Console console = new Console(socketClient, collector);
            console.send("{\"event\":\"auth\",\"args\":[\"" + token + "\"]}");
            return console;
        }

        String tokenFor(String id) throws Exception {
            return json(get("/api/client/servers/" + id + "/websocket"))
                    .getAsJsonObject("data").get("token").getAsString();
        }

        void createServer(String id) throws Exception {
            Instance instance = Instance.server(id, 25600 + Math.abs(id.hashCode() % 500));
            core.create(instance);
            Files.writeString(core.instanceDirectory(id).resolve(instance.jar()), "a stand-in for a real jar");
        }
    }

    private record Console(WebSocket socket, Collector collector) {
        void send(String frame) throws Exception {
            socket.sendText(frame, true).get(5, TimeUnit.SECONDS);
        }

        String awaitContaining(String needle, Duration timeout) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeout.toMillis();
            while (System.currentTimeMillis() < deadline) {
                String frame = collector.messages.poll(50, TimeUnit.MILLISECONDS);
                if (frame != null && frame.contains(needle)) {
                    return frame;
                }
            }
            throw new AssertionError("no frame containing <" + needle + "> arrived");
        }

        /** Every frame that arrives within the window, in order. The queue is drained. */
        List<String> drain(Duration window) throws InterruptedException {
            List<String> frames = new java.util.ArrayList<>();
            long deadline = System.currentTimeMillis() + window.toMillis();
            while (System.currentTimeMillis() < deadline) {
                String frame = collector.messages.poll(50, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    frames.add(frame);
                }
            }
            return frames;
        }

        void close() {
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                socket.abort();
            }
        }
    }

    private static final class Collector implements WebSocket.Listener {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }
    }

    private Fixture start(Path root) throws Exception {
        CoreConfig config = new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", "");
        Core core = new Core(root, config, (instance, directory) -> new SubprocessRuntime(instance, directory,
                ServerScreensTest::echoProcess, 2_000));
        UserStore users = new UserStore(root.resolve("runtime/users.json"));
        users.ensureOwner(OWNER, PASSWORD);
        GrantStore grants = new GrantStore(root.resolve("runtime/grants.json"));
        InviteStore invites = new InviteStore(root.resolve("runtime/invites.json"));
        ActivityLog activity = new ActivityLog(root.resolve("runtime/activity.jsonl"));
        Backups backups = new Backups(root.resolve("runtime/backups"));
        SoftwareCatalog software = new SoftwareCatalog(url -> { throw new java.io.IOException("the tests have no network"); });
        PanelTokens tokens = new PanelTokens(SECRET, Duration.ofHours(1));
        PanelServer server = new PanelServer("127.0.0.1", 0,
                new PanelServlet(core, config, users, grants, invites, activity, software, backups, tokens, new Authorizer(grants), new WebAssets(),
                        Duration.ofHours(1), SECRET, net.hydra.core.Marketplace.overHttp(), new net.hydra.core.Schedules(root.resolve("runtime/schedules.json"))),
                core, SECRET);
        server.start();
        HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        return new Fixture(core, users, grants, server, http, "http://127.0.0.1:" + server.port());
    }

    /** A stand-in server that echoes every command back, so a console test proves delivery. */
    private static List<String> echoProcess() {
        String java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        return List.of(java, "-cp", System.getProperty("java.class.path"), "net.hydra.testing.TestProcess", "echo");
    }

    @Test
    void theServerDetailCarriesWhatTheInterfaceRenders(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> response = panel.get("/api/client/servers/survival");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = panel.json(response);
        JsonObject attributes = body.getAsJsonObject("attributes");
        assertEquals("server", body.get("object").getAsString());
        assertEquals("survival", attributes.get("identifier").getAsString());
        assertEquals("survival", attributes.get("server_identifier").getAsString());
        assertTrue(attributes.get("status").isJsonNull(),
                "a server that has never run has no daemon state; guessing one is what put every screen behind"
                        + " a 'restoring from backup' overlay");
        assertFalse(attributes.get("invocation").getAsString().isBlank());
        assertTrue(attributes.has("relationships"));
        assertTrue(body.getAsJsonObject("meta").get("is_server_owner").getAsBoolean());
        JsonObject allocation = attributes.getAsJsonObject("relationships").getAsJsonObject("allocations")
                .getAsJsonArray("data").get(0).getAsJsonObject().getAsJsonObject("attributes");
        assertEquals("127.0.0.1", allocation.get("ip").getAsString(),
                "the address shown is the one the panel was reached on, not the 0.0.0.0 the core binds");
        assertEquals(25600 + Math.abs("survival".hashCode() % 500), allocation.get("port").getAsInt());
    }

    @Test
    void aStrangerCannotSeeAnotherServersDetail(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.createServer("lobby");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "lobby", Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        assertEquals(403, panel.get("/api/client/servers/survival").statusCode());
        assertEquals(200, panel.get("/api/client/servers/lobby").statusCode());
        assertEquals(404, panel.get("/api/client/servers/does-not-exist").statusCode());
    }

    @Test
    void aSubuserSeesOnlyThePermissionsTheyWereGiven(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ, Permission.POWER));
        panel.login("bob", "another long password");

        JsonObject meta = panel.json(panel.get("/api/client/servers/survival")).getAsJsonObject("meta");

        assertFalse(meta.get("is_server_owner").getAsBoolean());
        List<String> permissions = meta.getAsJsonArray("user_permissions").asList().stream()
                .map(com.google.gson.JsonElement::getAsString).toList();
        assertTrue(permissions.contains("websocket.connect"), permissions.toString());
        assertTrue(permissions.contains("control.start"), permissions.toString());
        assertFalse(permissions.contains("file.write"), "nothing may be granted that was not granted");
        assertFalse(permissions.contains("control.console"), permissions.toString());
    }

    @Test
    void powerStartsAndStopsTheServer(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> started = panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}");
        assertEquals(204, started.statusCode(), started.body());
        assertEquals("running", panel.awaitState("survival", "running"));

        JsonObject resources = panel.json(panel.get("/api/client/servers/survival/resources"))
                .getAsJsonObject("attributes");
        assertEquals("running", resources.get("current_state").getAsString());
        assertTrue(resources.getAsJsonObject("resources").has("memory_bytes"));
        assertTrue(resources.getAsJsonObject("resources").get("uptime").getAsLong() >= 0);

        HttpResponse<String> stopped = panel.post("/api/client/servers/survival/power", "{\"signal\":\"stop\"}");
        assertEquals(204, stopped.statusCode(), stopped.body());
        assertEquals("offline", panel.awaitState("survival", "offline"));
    }

    @Test
    void anUnknownPowerSignalIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> response = panel.post("/api/client/servers/survival/power", "{\"signal\":\"explode\"}");

        assertEquals(422, response.statusCode(), response.body());
    }

    @Test
    void aSubuserWithoutThePowerPermissionIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        HttpResponse<String> response = panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}");

        assertEquals(403, response.statusCode(), response.body());
        assertEquals("offline", panel.awaitState("survival", "offline"));
    }

    /**
     * The power buttons on the console page, sent exactly as the interface sends them.
     *
     * <p>{@code PowerButtons.tsx} does not call the REST route: it sends {@code set state} over the console
     * websocket. This core answered that event with an empty case, so every power button did nothing while
     * the console's own commands - which arrive as {@code send command} - kept working, which is exactly the
     * report "the commands go through, the buttons do not".
     */
    @Test
    void thePowerButtonsOnTheConsoleSocketStartAndStopTheServer(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));

            console.send("{\"event\":\"set state\",\"args\":[\"start\"]}");
            assertEquals("running", panel.awaitState("survival", "running"));

            console.send("{\"event\":\"set state\",\"args\":[\"stop\"]}");
            assertEquals("offline", panel.awaitState("survival", "offline"));
        } finally {
            console.close();
        }
    }

    /**
     * A server that exists but has never run still gets a console.
     *
     * <p>Authenticating looked the runtime up with {@code runtime(id)}, which is empty until the first start - 
     * so every stopped server, and every server at all right after the core restarts, was told "the server is
     * not known to this core" and had its socket closed. The interface then never had an instance to send a
     * power action with, so Start could not bring such a server up.
     */
    @Test
    void theConsoleOfAServerThatHasNeverStartedIsNotRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            String frame = console.awaitContaining("\"auth", Duration.ofSeconds(5));

            assertTrue(frame.contains("auth success"),
                    "an offline server's console must authenticate, not be refused: " + frame);
        } finally {
            console.close();
        }
    }

    /**
     * The console keeps up when the core replaces a server's runtime.
     *
     * <p>Changing a setting - the Java version, the memory, the jar - makes the core build a new runtime
     * object at the next start, and a socket that held the old one went deaf: its console stopped printing
     * and its power buttons kept the last state they had heard, so a server that was actually running showed
     * a dead Stop button until the page was reloaded.
     */
    @Test
    void theConsoleFollowsTheRuntimeWhenTheCoreReplacesIt(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));
            console.drain(Duration.ofMillis(700));

            // Change a setting, then start: the start is where the core builds a runtime for the new instance.
            panel.put("/api/client/servers/survival/startup/variable",
                    "{\"key\":\"SERVER_MEMORY\",\"value\":\"3072\"}");
            console.send("{\"event\":\"set state\",\"args\":[\"start\"]}");
            assertEquals("running", panel.awaitState("survival", "running"));

            String status = console.awaitContaining("running", Duration.ofSeconds(10));
            assertTrue(status.contains("\"status\""),
                    "the socket has to follow the runtime swap instead of keeping the state it heard first: "
                            + status);
        } finally {
            console.close();
        }
    }

    @Test
    void aSubuserWithoutThePowerPermissionCannotStopTheServerOverTheSocket(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);
        panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}");
        panel.awaitState("survival", "running");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.login("bob", "another long password");

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));

            console.send("{\"event\":\"set state\",\"args\":[\"stop\"]}");

            console.awaitContaining("do not have permission", Duration.ofSeconds(5));
            assertEquals("running", panel.awaitState("survival", "running"),
                    "a socket without the power permission must not be able to stop the server");
        } finally {
            console.close();
        }
    }

    /**
     * The history arrives once, and only because the interface asked for it.
     *
     * <p>Its console clears its terminal and sends "send logs" the moment it connects. Pushing the tail from
     * this side as well - which this core did - made every old line arrive twice, in two frames, and an
     * operator read their own console in duplicate. Wings answers that request and pushes nothing.
     */
    @Test
    void theHistoryArrivesOnceAndOnlyBecauseTheInterfaceAsks(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);
        panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}");
        panel.awaitState("survival", "running");
        panel.post("/api/client/servers/survival/power", "{\"signal\":\"stop\"}");
        panel.awaitState("survival", "offline");

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));
            console.send("{\"event\":\"send logs\",\"args\":[]}");

            List<String> frames = console.drain(Duration.ofSeconds(2));

            assertEquals(1, frames.stream().filter(frame -> frame.contains("READY")).count(),
                    "one line of history, one frame: " + frames);
        } finally {
            console.close();
        }
    }

    @Test
    void theConsoleStreamsOutputAndDeliversCommands(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);
        panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}");
        panel.awaitState("survival", "running");

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));
            String status = console.awaitContaining("\"status\"", Duration.ofSeconds(5));
            assertTrue(status.contains("running"), status);
            console.awaitContaining("READY", Duration.ofSeconds(5));

            console.send("{\"event\":\"send command\",\"args\":[\"say hi\"]}");

            String echoed = console.awaitContaining("GOT say hi", Duration.ofSeconds(10));
            assertTrue(echoed.contains("console output"), echoed);
        } finally {
            console.close();
        }
    }

    /**
     * The frames have to be the shapes the interface's own code parses, not shapes that merely look right.
     *
     * <p>Its console writes {@code args[0]} with {@code writeln} - a string - and its stats block runs
     * {@code JSON.parse(args[0])} and then reads {@code network.rx_bytes} - a JSON *string* of a nested
     * object. Both were sent as something else, and the result was a console that stayed empty and numbers
     * that stayed at zero on a running server, while every test still passed because they only looked for
     * the event's name.
     */
    @Test
    void theFramesAreTheShapesTheInterfaceParses(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);
        panel.post("/api/client/servers/survival/power", "{\"signal\":\"start\"}");
        panel.awaitState("survival", "running");

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));

            String output = console.awaitContaining("READY", Duration.ofSeconds(10));
            JsonObject outputFrame = JsonParser.parseString(output).getAsJsonObject();
            assertTrue(outputFrame.getAsJsonArray("args").get(0).isJsonPrimitive(),
                    "the console writes args[0] with writeln, so it has to be a line, not a list of them: "
                            + output);
            assertTrue(outputFrame.getAsJsonArray("args").get(0).getAsString().contains("READY"), output);

            console.send("{\"event\":\"send stats\",\"args\":[]}");
            String statsFrame = console.awaitContaining("\"stats\"", Duration.ofSeconds(5));
            JsonObject frame = JsonParser.parseString(statsFrame).getAsJsonObject();
            String payload = frame.getAsJsonArray("args").get(0).getAsString();
            JsonObject stats = JsonParser.parseString(payload).getAsJsonObject();

            assertTrue(stats.has("memory_bytes") && stats.has("cpu_absolute") && stats.has("disk_bytes"),
                    payload);
            assertTrue(stats.getAsJsonObject("network").has("rx_bytes"),
                    "the interface reads network.rx_bytes, not network_rx_bytes: " + payload);
            assertTrue(stats.has("uptime"), payload);
        } finally {
            console.close();
        }
    }

    @Test
    void theConsoleHistoryCanBeReadWithoutASocket(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.core().runtimeFor("survival").console().append("a line the operator should see");
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> response = panel.get("/api/client/servers/survival/logs?size=10");

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(panel.json(response).get("data").getAsString().contains("a line the operator should see"));

        UserStore.User bob = panel.users().create("bob", "bob@example.com", "another long password",
                UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.FILES_READ));
        panel.login("bob", "another long password");
        assertEquals(403, panel.get("/api/client/servers/survival/logs").statusCode(),
                "reading the console needs the permission that grants it");
    }

    @Test
    void aConsoleTokenForAnUnknownServerIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        com.google.gson.JsonObject claims = new com.google.gson.JsonObject();
        claims.addProperty("server_uuid", "ghost");
        claims.addProperty("user_uuid", "u1");
        claims.addProperty("exp", (System.currentTimeMillis() + 60_000) / 1000);
        Console console = panel.connect("survival", Jwt.sign(SECRET, claims));
        try {
            // The interface's own vocabulary for a token it cannot use: it shows the reason and stops
            // trying. `auth error` was a word only this core understood, so the interface ignored it.
            console.awaitContaining("\"jwt error\"", Duration.ofSeconds(5));
        } finally {
            console.close();
        }
    }

    @Test
    void aConsoleWithoutTheWritePermissionCannotSendCommands(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.CONSOLE_READ));
        panel.core().start("survival");
        panel.login("bob", "another long password");

        Console console = panel.connect("survival", panel.tokenFor("survival"));
        try {
            console.awaitContaining("\"auth success\"", Duration.ofSeconds(5));
            console.send("{\"event\":\"send command\",\"args\":[\"say hi\"]}");

            String refusal = console.awaitContaining("daemon message", Duration.ofSeconds(5));
            assertTrue(refusal.contains("permission"), refusal);
            // And the process never saw it: no echo frame may arrive.
            String late = console.collector.messages.poll(1, TimeUnit.SECONDS);
            assertTrue(late == null || !late.contains("GOT say hi"), "the command reached the process anyway");
        } finally {
            console.close();
        }
    }

    @Test
    void renamingAServerChangesItEverywhere(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> response = panel.post("/api/client/servers/survival/settings/rename",
                "{\"name\":\"Survival World\",\"description\":\"the one with the farm\"}");

        assertEquals(204, response.statusCode(), response.body());
        JsonObject attributes = panel.json(panel.get("/api/client/servers/survival")).getAsJsonObject("attributes");
        assertEquals("Survival World", attributes.get("name").getAsString());
        assertEquals("the one with the farm", attributes.get("description").getAsString());
        assertNotNull(panel.core().instances().stream().filter(i -> i.id().equals("survival")).findFirst()
                .orElseThrow().description());
    }
}