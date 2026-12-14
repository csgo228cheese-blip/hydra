package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import net.hydra.core.ActivityLog;
import net.hydra.core.Authorizer;
import net.hydra.core.Backups;
import net.hydra.core.Core;
import net.hydra.core.CoreConfig;
import net.hydra.core.GrantStore;
import net.hydra.core.InviteStore;
import net.hydra.core.JavaRuntimes;
import net.hydra.core.Marketplace;
import net.hydra.core.PanelTokens;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Forge installed **through the panel**, the way an operator actually does it: create the server with the
 * interface's own endpoint, let the core run Forge's installer, then start it and watch its output.
 *
 * <p>Tagged {@code live}: it downloads Forge's installer, its libraries and a Minecraft server, then boots a
 * modded server. That is the only way to know the installer path is wired to the screens rather than only to
 * the core's own API - which is what an earlier version of this work proved and the operator rightly
 * refused to take on faith.
 */
@Tag("live")
class LiveForgeThroughThePanelTest {

    private static final String OWNER = "operator";
    private static final String PASSWORD = "a long password for the live test";
    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    private String base;

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Content-Type", "application/json")
                        .header("X-XSRF-TOKEN", csrf())
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String csrf() {
        return ((CookieManager) http.cookieHandler().orElseThrow()).getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                .map(java.net.HttpCookie::getValue)
                .findFirst().orElse("");
    }

    private boolean installing() throws Exception {
        JsonObject attributes = JsonParser.parseString(get("/api/client/servers/modded").body()).getAsJsonObject()
                .getAsJsonObject("attributes");
        return attributes.has("is_installing") && attributes.get("is_installing").getAsBoolean();
    }

    private String console() throws Exception {
        JsonObject answer = JsonParser.parseString(get("/api/client/servers/modded/logs").body()).getAsJsonObject();
        return answer.get("data").getAsString();
    }

    private String awaitConsole(String wanted, Duration limit) throws Exception {
        long deadline = System.currentTimeMillis() + limit.toMillis();
        String seen = "";
        while (System.currentTimeMillis() < deadline) {
            seen = console();
            if (seen.contains(wanted)) {
                return seen;
            }
            Thread.sleep(2_000);
        }
        return seen;
    }

    @Test
    void forgeIsCreatedInstalledAndStartedThroughTheInterfacesOwnEndpoints(@TempDir Path root) throws Exception {
        CoreConfig config = new CoreConfig("127.0.0.1", 8080, 25565, 4096, java.util.List.of(), "", "");
        JavaRuntimes runtimes = JavaRuntimes.overHttp(root);
        Core core = Core.withJavaResolver(root, config,
                major -> runtimes.executableFor(major).executable());
        UserStore users = new UserStore(root.resolve("runtime/users.json"));
        users.ensureOwner(OWNER, PASSWORD);
        GrantStore grants = new GrantStore(root.resolve("runtime/grants.json"));
        ActivityLog activity = new ActivityLog(root.resolve("runtime/activity.jsonl"));
        PanelTokens tokens = new PanelTokens(SECRET, Duration.ofHours(1));
        PanelServlet servlet = new PanelServlet(core, config, users, grants,
                new InviteStore(root.resolve("runtime/invites.json")), activity, SoftwareCatalog.overHttp(),
                new Backups(root.resolve("runtime/backups")), tokens, new Authorizer(grants), new WebAssets(),
                Duration.ofHours(1), SECRET, Marketplace.overHttp(),
                new net.hydra.core.Schedules(root.resolve("runtime/schedules.json")));
        try (PanelServer server = new PanelServer("127.0.0.1", 0, servlet, core, SECRET)) {
            server.start();
            base = "http://127.0.0.1:" + server.port();

            get("/sanctum/csrf-cookie");
            assertEquals(200, post("/auth/login", "{\"user\":\"" + OWNER + "\",\"password\":\"" + PASSWORD + "\"}")
                    .statusCode());

            HttpResponse<String> created = post("/api/client/servers",
                    "{\"id\":\"modded\",\"provider\":\"forge\",\"version\":\"1.20.1\",\"memoryMb\":2048,\"cpus\":2}");
            System.out.println("[live] create -> " + created.statusCode() + " " + created.body());
            assertEquals(201, created.statusCode(), created.body());

            String afterInstall = awaitConsole("Ready:", Duration.ofMinutes(25));
            System.out.println("[live] install log, last lines:");
            java.util.List<String> lines = afterInstall.lines().toList();
            lines.subList(Math.max(0, lines.size() - 25), lines.size())
                    .forEach(line -> System.out.println("[live]   " + line));
            assertTrue(afterInstall.contains("Started from"), "the installer must have written its arguments file");
            assertEquals(net.hydra.core.LaunchMode.ARGS_FILE,
                    core.instances().get(0).launchMode(), "and the server must be set to start from it");

            // The interface waits for the install to be reported finished before it offers Start; a request in
            // that window is refused on purpose.
            long deadline = System.currentTimeMillis() + 60_000;
            while (System.currentTimeMillis() < deadline && installing()) {
                Thread.sleep(500);
            }
            assertFalse(installing(), "the install must report itself finished");
            assertEquals(204, post("/api/client/servers/modded/power", "{\"signal\":\"start\"}").statusCode());
            String started = awaitConsole("Done (", Duration.ofMinutes(8));
            System.out.println("[live] boot log (tail):");
            started.lines().filter(line -> line.contains("Forge") || line.contains("ModLauncher")
                            || line.contains("Done ("))
                    .limit(6).forEach(line -> System.out.println("[live]   " + line));
            assertTrue(started.contains("Done ("), "the server has to reach its own boot message: "
                    + started.lines().reduce((first, second) -> second).orElse(""));

            assertEquals(204, post("/api/client/servers/modded/power", "{\"signal\":\"stop\"}").statusCode());
            Thread.sleep(2_000);
            assertTrue(Files.isDirectory(root.resolve("instances/modded/libraries")),
                    "Forge's libraries are where the server directory expects them");
            System.out.println("[live] stopped; libraries present");
        }
    }
}