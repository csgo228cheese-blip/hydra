package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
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
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The panel over real HTTP: the interface must be served, the login must set a session, and the API
 * must only ever show a person the servers they may see.
 *
 * <p>These tests use the real Jetty server on an ephemeral port and a real cookie jar, because the
 * interesting failures here - a cookie that is not set, a path that escapes the asset tree, a
 * permission check that silently passes - are invisible to a unit test of the handler.
 */
class PanelServletTest {

    private static final String OWNER = "operator";
    private static final String PASSWORD = "a password from the config";
    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes();

    private PanelFixture panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private record PanelFixture(Core core, UserStore users, GrantStore grants, PanelServer server,
                                HttpClient http, String base) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
            core.close();
        }

        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, String json, String csrfHeader) throws Exception {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (csrfHeader != null) {
                builder.header("X-XSRF-TOKEN", csrfHeader);
            }
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        JsonObject json(HttpResponse<String> response) {
            return JsonParser.parseString(response.body()).getAsJsonObject();
        }

        String csrfValue() {
            return http.cookieHandler().map(handler -> ((CookieManager) handler).getCookieStore().getCookies())
                    .orElse(List.of()).stream()
                    .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                    .map(java.net.HttpCookie::getValue).findFirst().orElse("");
        }

        void login(String user, String password) throws Exception {
            get("/sanctum/csrf-cookie");
            HttpResponse<String> response = post("/auth/login",
                    "{\"user\":\"" + user + "\",\"password\":\"" + password + "\"}", null);
            assertEquals(200, response.statusCode(), response.body());
        }
    }

    private PanelFixture start(Path root) throws Exception {
        CoreConfig config = new CoreConfig("127.0.0.1", 8080, 25565, 0, List.of(), "", "");
        Core core = new Core(root, config, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        });
        UserStore users = new UserStore(root.resolve("runtime/users.json"));
        users.ensureOwner(OWNER, PASSWORD);
        GrantStore grants = new GrantStore(root.resolve("runtime/grants.json"));
        InviteStore invites = new InviteStore(root.resolve("runtime/invites.json"));
        ActivityLog activity = new ActivityLog(root.resolve("runtime/activity.jsonl"));
        Backups backups = new Backups(root.resolve("runtime/backups"));
        SoftwareCatalog software = new SoftwareCatalog(url -> { throw new java.io.IOException("the tests have no network"); });
        PanelTokens tokens = new PanelTokens("0123456789abcdef0123456789abcdef".getBytes(), Duration.ofHours(1));
        PanelServer server = new PanelServer("127.0.0.1", 0, new PanelServlet(core, config, users, grants, invites, activity, software, backups, tokens,
                new Authorizer(grants), new WebAssets(), Duration.ofHours(1), SECRET, net.hydra.core.Marketplace.overHttp(), new net.hydra.core.Schedules(root.resolve("runtime/schedules.json"))),
                core, SECRET);
        server.start();
        HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        return new PanelFixture(core, users, grants, server, http, "http://127.0.0.1:" + server.port());
    }

    @Test
    void theInterfaceShellIsServedAtTheRoot(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> response = panel.get("/");

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(response.body().contains("<div id=\"app\"></div>"), "the React app needs its mount point");
        assertTrue(response.body().contains("window.SiteConfiguration"), "the app reads its settings from here");
        assertTrue(response.body().contains("/assets/bundle."), "the built interface must be linked");
        assertFalse(response.body().contains("window.PterodactylUser"),
                "an anonymous visitor must not be handed a user object");
    }

    @Test
    void theAuthAreaGetsItsOwnShell(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> response = panel.get("/auth/login");

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("bg-neutral-900"), "the login page uses the auth palette");
        assertFalse(response.body().contains("modal-portal"), "and has no dashboard container");
    }

    @Test
    void theBuiltInterfaceIsServedAsJavaScript(@TempDir Path root) throws Exception {
        panel = start(root);

        String shell = panel.get("/").body();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("assets/(bundle\\.[a-f0-9]+\\.js)")
                .matcher(shell);
        assertTrue(matcher.find(), "the shell has to reference the bundle it was built with");
        String bundle = matcher.group(1);

        HttpResponse<String> response = panel.get("/assets/" + bundle);

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("javascript"));
        assertTrue(response.body().length() > 100_000, "the bundle must be the real one, not a placeholder");
    }

    @Test
    void anAssetPathCannotClimbOutOfTheAssetTree(@TempDir Path root) throws Exception {
        panel = start(root);

        for (String attempt : List.of("/assets/../../pom.xml", "/assets/..%2f..%2fpom.xml",
                "/assets/..%5c..%5cpom.xml", "/assets//etc/passwd")) {
            assertNotEquals(200, panel.get(attempt).statusCode(), "must not serve: " + attempt);
        }
    }

    @Test
    void theInterfaceGetsItsCsrfCookie(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> response = panel.get("/sanctum/csrf-cookie");

        assertEquals(204, response.statusCode());
        assertEquals(64, panel.csrfValue().length(), "axios mirrors this cookie into X-XSRF-TOKEN");
    }

    @Test
    void theOwnerCanSignInAndReadTheServerList(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.core().create(Instance.server("survival", 25566));
        panel.core().create(Instance.server("lobby", 25567));

        panel.login(OWNER, PASSWORD);
        HttpResponse<String> response = panel.get("/api/client");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = panel.json(response);
        assertEquals("list", body.get("object").getAsString());
        assertEquals(2, body.getAsJsonArray("data").size());
        assertEquals(2, body.getAsJsonObject("meta").getAsJsonObject("pagination").get("total").getAsInt());
        JsonObject first = body.getAsJsonArray("data").get(0).getAsJsonObject();
        assertEquals("server", first.get("object").getAsString());
        assertTrue(first.getAsJsonObject("attributes").has("limits"), "the dashboard draws limits from here");
        assertTrue(first.getAsJsonObject("attributes").has("relationships"));
    }

    @Test
    void aWrongPasswordIsRefusedInTheShapeTheInterfaceShows(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.get("/sanctum/csrf-cookie");

        HttpResponse<String> response = panel.post("/auth/login",
                "{\"user\":\"" + OWNER + "\",\"password\":\"wrong\"}", null);

        assertEquals(422, response.statusCode());
        String detail = panel.json(response).getAsJsonArray("errors").get(0).getAsJsonObject()
                .get("detail").getAsString();
        assertTrue(detail.contains("credentials"), detail);
    }

    @Test
    void theApiRefusesAnonymousCalls(@TempDir Path root) throws Exception {
        panel = start(root);

        HttpResponse<String> response = panel.get("/api/client");

        assertEquals(401, response.statusCode());
        assertEquals("AuthenticationException", panel.json(response).getAsJsonArray("errors").get(0)
                .getAsJsonObject().get("code").getAsString());
    }

    @Test
    void aUserOnlySeesTheServersTheyHaveAccessTo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.core().create(Instance.server("survival", 25566));
        panel.core().create(Instance.server("lobby", 25567));
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "lobby", Set.of(Permission.CONSOLE_READ));

        panel.login("bob", "another long password");
        HttpResponse<String> response = panel.get("/api/client");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(1, panel.json(response).getAsJsonArray("data").size(),
                "a subuser must never learn that other servers exist");
    }

    @Test
    void aMutationWithoutTheCsrfHeaderIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> withoutHeader = panel.post("/api/client/servers/whatever/power", "{}", null);
        HttpResponse<String> withHeader = panel.post("/api/client/servers/whatever/power", "{}", panel.csrfValue());

        assertEquals(419, withoutHeader.statusCode(), withoutHeader.body());
        assertEquals(404, withHeader.statusCode(),
                "with a valid token the request gets past the CSRF check and fails on the unknown server instead");
    }

    @Test
    void thePermissionCatalogueDescribesOnlyWhatTheCoreCanDo(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.login(OWNER, PASSWORD);

        HttpResponse<String> response = panel.get("/api/client/permissions");

        assertEquals(200, response.statusCode());
        JsonObject permissions = panel.json(response).getAsJsonObject("attributes").getAsJsonObject("permissions");
        assertTrue(permissions.has("control"), permissions.toString());
        assertTrue(permissions.has("file"), permissions.toString());
        assertTrue(permissions.has("database"),
                "databases are wired now, so the group belongs in the dialog: " + permissions);
        assertTrue(permissions.has("allocation"),
                "port allocations are wired now too, so their group belongs in the dialog: " + permissions);
        assertFalse(permissions.has("sftp"),
                "a group we cannot honour must not be offered in the subuser dialog: " + permissions);
    }
}
