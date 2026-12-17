package net.hydra.panel;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import net.hydra.core.ActivityLog;
import net.hydra.core.ApiKeys;
import net.hydra.core.Authorizer;
import net.hydra.core.Backups;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.Core;
import net.hydra.core.CoreConfig;
import net.hydra.core.GrantStore;
import net.hydra.core.Instance;
import net.hydra.core.InviteStore;
import net.hydra.core.PanelTokens;
import net.hydra.core.ServerRuntime;
import net.hydra.core.UserStore;

/**
 * The panel, wired to a real core and listening on an ephemeral port, for the screen tests.
 *
 * <p>Kept in one place so every test that talks to the panel talks to the same thing: a cookie jar,
 * the CSRF dance the interface performs, and a login that fails loudly instead of returning a
 * redirect a test would silently follow.
 */
final class PanelTestKit implements AutoCloseable {

    static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes();
    static final String OWNER = "operator";
    static final String PASSWORD = "a password from the config";

    /**
     * What the stand-in GitHub answers for the update check: a release far newer than anything this core runs,
     * with an asset that cannot be downloaded.
     */
    static final String CANNED_RELEASE = "{\"tag_name\":\"v9.9.9\",\"name\":\"HYDRA Core 9.9.9\","
            + "\"body\":\"what changed in it\",\"published_at\":\"2027-01-01T00:00:00Z\","
            + "\"html_url\":\"https://example.invalid/releases/tag/v9.9.9\",\"assets\":[{"
            + "\"name\":\"hydra-core-9.9.9.jar\",\"browser_download_url\":\"https://example.invalid/hydra.jar\","
            + "\"size\":1234,\"digest\":\"sha256:abcdef\"}]}";

    private final Core core;
    private final UserStore users;
    private final GrantStore grants;
    private final InviteStore invites;
    private final ActivityLog activity;
    private final net.hydra.core.Schedules schedules;
    private final PanelServer server;
    private final HttpClient http;
    private final ApiKeys apiKeys;
    private final String base;

    private PanelTestKit(Core core, UserStore users, GrantStore grants, InviteStore invites, ActivityLog activity,
                             net.hydra.core.Schedules schedules, PanelServer server,
                         HttpClient http, ApiKeys apiKeys, String base) {
        this.core = core;
        this.users = users;
        this.grants = grants;
        this.invites = invites;
        this.activity = activity;
        this.schedules = schedules;
        this.server = server;
        this.http = http;
        this.apiKeys = apiKeys;
        this.base = base;
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes) throws Exception {
        return start(root, runtimes, new SoftwareCatalog(url -> {
            throw new java.io.IOException("the tests have no network");
        }));
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, SoftwareCatalog catalogue) throws Exception {
        return start(root, runtimes, catalogue, false);
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, SoftwareCatalog catalogue,
                              boolean emailEnabled) throws Exception {
        return start(root, runtimes, catalogue, emailEnabled, CoreConfig.Smtp.NONE, "");
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, SoftwareCatalog catalogue, boolean emailEnabled,
                              CoreConfig.Smtp smtp, String panelUrl) throws Exception {
        return start(root, runtimes, catalogue, emailEnabled, smtp, panelUrl, new net.hydra.core.Marketplace(url -> {
            throw new java.io.IOException("the tests have no catalogue");
        }));
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, SoftwareCatalog catalogue, boolean emailEnabled,
                              CoreConfig.Smtp smtp, String panelUrl, net.hydra.core.Marketplace marketplace)
            throws Exception {
        return start(root, runtimes, catalogue, emailEnabled, smtp, panelUrl, marketplace,
                CoreConfig.Database.DISABLED, null);
    }

    /**
     * A stand whose panel has a MySQL host configured, and - because no test may depend on a database server - 
     * a caller-supplied connection. Production always builds that connection from the configuration; a test
     * hands in a fake and still exercises every shape the interface reads.
     */
    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, CoreConfig.Database database,
                              net.hydra.core.MySqlAdmin sql) throws Exception {
        return start(root, runtimes, new SoftwareCatalog(url -> {
            throw new java.io.IOException("the tests have no network");
        }), false, CoreConfig.Smtp.NONE, "", new net.hydra.core.Marketplace(url -> {
            throw new java.io.IOException("the tests have no catalogue");
        }), database, sql, List.of());
    }

    /**
     * A stand whose container owns the extra ports an operator declared - which is the pool the Network screen
     * hands out. Without it there is nowhere to get a second port from, and the screen says so.
     */
    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, List<Integer> ownedPorts) throws Exception {
        return start(root, runtimes, new SoftwareCatalog(url -> {
            throw new java.io.IOException("the tests have no network");
        }), false, CoreConfig.Smtp.NONE, "", new net.hydra.core.Marketplace(url -> {
            throw new java.io.IOException("the tests have no catalogue");
        }), CoreConfig.Database.DISABLED, null, ownedPorts);
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, SoftwareCatalog catalogue, boolean emailEnabled,
                              CoreConfig.Smtp smtp, String panelUrl, net.hydra.core.Marketplace marketplace,
                              CoreConfig.Database database, net.hydra.core.MySqlAdmin sql) throws Exception {
        return start(root, runtimes, catalogue, emailEnabled, smtp, panelUrl, marketplace, database, sql, List.of());
    }

    static PanelTestKit start(Path root, Core.RuntimeFactory runtimes, SoftwareCatalog catalogue, boolean emailEnabled,
                              CoreConfig.Smtp smtp, String panelUrl, net.hydra.core.Marketplace marketplace,
                              CoreConfig.Database database, net.hydra.core.MySqlAdmin sql, List<Integer> ownedPorts)
            throws Exception {
        CoreConfig config = new CoreConfig("127.0.0.1", 8080, 25565, 0, ownedPorts, panelUrl, "")
                .withEmail(new CoreConfig.Email(emailEnabled, smtp))
                .withDatabase(database);
        Core core = new Core(root, config, runtimes);
        UserStore users = new UserStore(root.resolve("runtime/users.json"));
        users.ensureOwner(OWNER, PASSWORD);
        GrantStore grants = new GrantStore(root.resolve("runtime/grants.json"));
        InviteStore invites = new InviteStore(root.resolve("runtime/invites.json"));
        ActivityLog activity = new ActivityLog(root.resolve("runtime/activity.jsonl"));
        net.hydra.core.Schedules schedules = new net.hydra.core.Schedules(root.resolve("runtime/schedules.json"));
        Backups backups = new Backups(root.resolve("runtime/backups"));
        ApiKeys apiKeys = new ApiKeys(root.resolve("runtime/api-keys.json"));
        SoftwareCatalog software = catalogue;
        PanelTokens tokens = new PanelTokens(SECRET, Duration.ofHours(1));
        PanelServlet servlet = new PanelServlet(core, config, users, grants, invites, activity, software, backups, tokens, new Authorizer(grants), new WebAssets(),
                Duration.ofHours(1), SECRET, marketplace, schedules, apiKeys, null, sql);
        // The update check is wired the way the launcher wires it, with GitHub replaced by a canned answer: a
        // screen test must never turn into a request to the internet, and the endpoint still has to be the real
        // one. The release it names is deliberately far in the future, so "an update is available" is what the
        // endpoint answers.
        servlet.onUpdates(new net.hydra.core.Updates("someone/hydra", "1.0.0", root, url -> CANNED_RELEASE));
        // A core that can replace itself, so that the answers this endpoint gives about updating are the ones a
        // real deployment gives. It never updates anything: the release above cannot be downloaded.
        servlet.onCoreUpdate(new PanelServlet.CoreUpdater() {
            @Override
            public PanelServlet.Refusal refuse(String file) {
                return null;
            }

            @Override
            public net.hydra.core.HotUpdate.Outcome update(String file, java.util.function.Consumer<String> log) {
                return new net.hydra.core.HotUpdate.Outcome(false, "this stand-in does not update anything", 0L);
            }
        });
        PanelServer server = new PanelServer("127.0.0.1", 0, servlet, core, SECRET);
        server.start();
        HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        return new PanelTestKit(core, users, grants, invites, activity, schedules, server, http, apiKeys,
                "http://127.0.0.1:" + server.port());
    }

    Core core() {
        return core;
    }

    ApiKeys apiKeys() {
        return apiKeys;
    }

    /**
     * A request authenticated by an API key and nothing else: no cookie jar, no CSRF header, exactly
     * what a script sends.
     */
    HttpResponse<String> withKey(String method, String path, String json, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + token);
        if (json == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    UserStore users() {
        return users;
    }

    GrantStore grants() {
        return grants;
    }

    net.hydra.core.Schedules schedules() {
        return schedules;
    }

    ActivityLog activity() {
        return activity;
    }

    InviteStore invites() {
        return invites;
    }

    /** True when the cookie jar holds a session, which is what signing in actually produces. */
    boolean accountsLoggedIn() {
        return http.cookieHandler()
                .map(handler -> ((CookieManager) handler).getCookieStore().getCookies())
                .orElse(List.of()).stream()
                .anyMatch(cookie -> cookie.getName().equals("pterodactyl_session") && !cookie.getValue().isEmpty());
    }

    /** A state-changing request with no CSRF header, which must never be accepted. */
    HttpResponse<String> sendWithoutCsrf(String path, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    String base() {
        return base;
    }

    HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<byte[]> getBytes(String absoluteUrl) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(absoluteUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    HttpResponse<String> post(String path, String json) throws Exception {
        return send("POST", path, json, "application/json");
    }

    HttpResponse<String> delete(String path) throws Exception {
        return send("DELETE", path, "", "application/json");
    }

    HttpResponse<String> put(String path, String json) throws Exception {
        return send("PUT", path, json, "application/json");
    }

    HttpResponse<String> send(String method, String path, String body, String contentType) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", contentType)
                .header("X-XSRF-TOKEN", csrf())
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Posts a body the container must parse as multipart, the way a browser upload does. */
    HttpResponse<String> upload(String path, String field, String fileName, byte[] content) throws Exception {
        String boundary = "----hydra" + System.nanoTime();
        byte[] head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                + "\"; filename=\"" + fileName + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + content.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(content, 0, body, head.length, content.length);
        System.arraycopy(tail, 0, body, head.length + content.length, tail.length);
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-XSRF-TOKEN", csrf())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    void logout() throws Exception {
        get("/auth/logout");
    }

    /**
     * A GET that presents a token as if it were the session cookie. Used to prove what is *not* a session:
     * a confirmation token from the two-factor checkpoint must not open the panel.
     */
    HttpResponse<String> getWithSession(String token, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Cookie", "pterodactyl_session=" + token)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** The base32 secret an authenticator app would hold for this account, read back the same way the panel does. */
    String twoFactorSecretOf(String username) throws Exception {
        String sealed = users.byUsername(username).orElseThrow().twoFactorSecret();
        return new net.hydra.core.SecretBox(SECRET).open(sealed);
    }

    /**
     * The database records this core has written, read the way the core reads them.
     *
     * <p>Reading the store directly is how a test asks a question no endpoint can answer any more: what became
     * of the record of a database whose server has just been deleted.
     */
    static List<net.hydra.core.Database> storedDatabases(Path root) {
        return new net.hydra.core.Databases(root.resolve("runtime/databases.json"),
                new net.hydra.core.SecretBox(SECRET)).all();
    }

    String csrf() {
        return cookieValue("XSRF-TOKEN");
    }

    /** The value of one cookie the panel set, for requests made outside the cookie jar. */
    String cookieValue(String name) {
        return http.cookieHandler()
                .map(handler -> ((CookieManager) handler).getCookieStore().getCookies())
                .orElse(List.of()).stream()
                .filter(cookie -> cookie.getName().equals(name))
                .map(java.net.HttpCookie::getValue).findFirst().orElse("");
    }

    void login(String user, String password) throws Exception {
        get("/sanctum/csrf-cookie");
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"user\":\"" + user + "\",\"password\":\"" + password + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new AssertionError("login failed: " + response.statusCode() + " " + response.body());
        }
    }

    void loginAsOwner() throws Exception {
        login(OWNER, PASSWORD);
    }

    JsonObject json(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    void createServer(String id) throws Exception {
        Instance instance = Instance.server(id, 25600 + Math.abs(id.hashCode() % 500));
        core.create(instance);
        Files.writeString(core.instanceDirectory(id).resolve(instance.jar()), "a stand-in for a real jar");
    }

    @Override
    public void close() {
        server.close();
        core.close();
    }
}