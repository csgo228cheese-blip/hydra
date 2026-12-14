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
import net.hydra.core.Schedules;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The one run that was still missing: a Forge server installed through the panel's own endpoints, started
 * through them, and seen reaching its own boot message.
 *
 * <p>It works in a fixed directory rather than a temporary one, and it skips the install when one is already
 * there, on purpose: Forge's installer downloads a few hundred megabytes, and a one-off network stall in a
 * throwaway directory is not evidence about this core. What it proves is the chain the operator actually
 * uses - create, install, start, boot - and it says in the log which half it reused.
 *
 * <p>Tagged {@code live}: run it on purpose.
 */
@Tag("live")
class LiveForgePanelBootTest {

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
                .map(java.net.HttpCookie::getValue).findFirst().orElse("");
    }

    private String console() throws Exception {
        return JsonParser.parseString(get("/api/client/servers/modded/logs").body()).getAsJsonObject()
                .get("data").getAsString();
    }

    private String awaitConsole(String wanted, Duration limit) throws Exception {
        long deadline = System.currentTimeMillis() + limit.toMillis();
        String seen = "";
        while (System.currentTimeMillis() < deadline) {
            seen = console();
            if (seen.contains(wanted)) {
                return seen;
            }
            Thread.sleep(3_000);
        }
        return seen;
    }

    private boolean installedAlready() {
        Path args = Path.of("target", "live-forge", "instances", "modded", "libraries");
        return Files.isDirectory(args);
    }

    @Test
    void aForgeServerInstalledThroughThePanelBootsAndItsBootMessageIsInTheConsole() throws Exception {
        Path root = Path.of("target", "live-forge").toAbsolutePath();
        Files.createDirectories(root);
        boolean reused = installedAlready();
        System.out.println("[live] server directory " + root + (reused ? " (install reused)" : " (fresh install)"));

        CoreConfig config = new CoreConfig("127.0.0.1", 8080, 25565, 4096, java.util.List.of(), "", "");
        JavaRuntimes runtimes = JavaRuntimes.overHttp(root);
        Core core = Core.withJavaResolver(root, config, major -> runtimes.executableFor(major).executable());
        UserStore users = new UserStore(root.resolve("runtime/users.json"));
        users.ensureOwner(OWNER, PASSWORD);
        GrantStore grants = new GrantStore(root.resolve("runtime/grants.json"));
        PanelTokens tokens = new PanelTokens(SECRET, Duration.ofHours(1));
        PanelServlet servlet = new PanelServlet(core, config, users, grants,
                new InviteStore(root.resolve("runtime/invites.json")),
                new ActivityLog(root.resolve("runtime/activity.jsonl")),
                SoftwareCatalog.overHttp(), new Backups(root.resolve("runtime/backups")), tokens,
                new Authorizer(grants), new WebAssets(), Duration.ofHours(1), SECRET, Marketplace.overHttp(),
                new Schedules(root.resolve("runtime/schedules.json")));
        try (PanelServer server = new PanelServer("127.0.0.1", 0, servlet, core, SECRET)) {
            server.start();
            base = "http://127.0.0.1:" + server.port();

            get("/sanctum/csrf-cookie");
            assertEquals(200, post("/auth/login", "{\"user\":\"" + OWNER + "\",\"password\":\"" + PASSWORD + "\"}")
                    .statusCode());

            if (!reused) {
                HttpResponse<String> created = post("/api/client/servers",
                        "{\"id\":\"modded\",\"provider\":\"forge\",\"version\":\"1.20.1\",\"memoryMb\":2048,\"cpus\":2}");
                assertEquals(201, created.statusCode(), created.body());
                String install = awaitConsole("Ready:", Duration.ofMinutes(30));
                if (!install.contains("Ready:")) {
                    System.out.println("[live] the install did not finish this time; last console lines:");
                    java.util.List<String> lines = install.lines().toList();
                    lines.subList(Math.max(0, lines.size() - 12), lines.size())
                            .forEach(line -> System.out.println("[live]   " + line));
                }
                assertTrue(install.contains("Ready:"), "the installer has to finish");
                assertTrue(install.contains("Started from"), "and record how the server starts");
            } else {
                // The install is already on disk and the instance is in the state file: the panel loads it
                // itself, and what is left to prove is the start.
                assertTrue(core.instances().stream().anyMatch(instance -> instance.id().equals("modded")),
                        "the existing server is known to the core: " + core.instances().size());
                assertTrue(Files.isRegularFile(root.resolve("instances/modded/libraries")
                        .resolve("net/minecraftforge/forge/1.20.1-47.4.28/win_args.txt"))
                        || Files.isRegularFile(root.resolve("instances/modded/libraries")
                        .resolve("net/minecraftforge/forge/1.20.1-47.4.28/unix_args.txt")),
                        "and the arguments file the installer wrote is still there");
            }

            long deadline = System.currentTimeMillis() + 60_000;
            while (System.currentTimeMillis() < deadline && installing()) {
                Thread.sleep(500);
            }
            assertFalse(installing(), "the install must report itself finished");

            assertEquals(204, post("/api/client/servers/modded/power", "{\"signal\":\"start\"}").statusCode(),
                    "the panel accepts start, and answers 204 like its own interface does");

            String booted = awaitConsole("Done (", Duration.ofMinutes(15));
            System.out.println("[live] boot evidence:");
            booted.lines().filter(line -> line.contains("Done (") || line.contains("ModLauncher")
                            || line.contains("Forge mod loading") || line.contains("Preparing"))
                    .limit(8).forEach(line -> System.out.println("[live]   " + line));
            if (!booted.contains("Done (")) {
                java.util.List<String> lines = booted.lines().toList();
                System.out.println("[live] no boot message yet; last lines:");
                lines.subList(Math.max(0, lines.size() - 12), lines.size())
                        .forEach(line -> System.out.println("[live]   " + line));
            }
            assertTrue(booted.contains("Done ("),
                    "a Forge server started through the panel has to reach its own boot message");

            assertEquals(204, post("/api/client/servers/modded/power", "{\"signal\":\"stop\"}").statusCode());
            Thread.sleep(3_000);
            System.out.println("[live] stopped after a successful boot");
        }
    }

    private boolean installing() throws Exception {
        JsonObject attributes = JsonParser.parseString(get("/api/client/servers/modded").body()).getAsJsonObject()
                .getAsJsonObject("attributes");
        return attributes.has("is_installing") && attributes.get("is_installing").getAsBoolean();
    }
}