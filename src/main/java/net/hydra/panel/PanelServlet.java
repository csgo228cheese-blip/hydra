package net.hydra.panel;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.hydra.Launcher;
import net.hydra.core.ActivityLog;
import net.hydra.core.ApiKeys;
import net.hydra.core.Authorizer;
import net.hydra.core.Backups;
import net.hydra.core.ConsoleBuffer;
import net.hydra.core.CurseForge;
import net.hydra.core.Core;
import net.hydra.core.CoreException;
import net.hydra.core.Database;
import net.hydra.core.Databases;
import net.hydra.core.MySqlAdmin;
import net.hydra.core.EmailTemplates;
import net.hydra.core.SmtpMailer;
import net.hydra.core.CoreConfig;
import net.hydra.core.GrantStore;
import net.hydra.core.InviteStore;
import net.hydra.core.Instance;
import net.hydra.core.InstanceFiles;
import net.hydra.core.DatabaseEngines;
import net.hydra.core.Downloader;
import net.hydra.core.LocalMariaDb;
import net.hydra.core.Marketplace;
import net.hydra.core.Modpacks;
import net.hydra.core.Schedules;
import net.hydra.core.ServerLayout;
import net.hydra.core.PanelTokens;
import net.hydra.core.Permission;
import net.hydra.core.PublicAddress;
import net.hydra.core.QrCodes;
import net.hydra.core.RecoveryCodes;
import net.hydra.core.SecretBox;
import net.hydra.core.Totp;
import net.hydra.core.ServerRuntime;
import net.hydra.core.ServerState;
import net.hydra.core.Software;
import net.hydra.core.SoftwareCatalog;
import net.hydra.core.TextEncoding;
import net.hydra.core.UserStore;

/**
 * The panel: the interface the operator actually sees, served from inside the jar.
 *
 * <p>The pages are the Pterodactyl interface's own built assets (see {@link WebAssets}); this
 * servlet supplies everything those assets ask for - the HTML shell with the globals the React app
 * reads, the Sanctum-style CSRF cookie its HTTP client expects, the login endpoint, and the Fractal
 * shaped JSON of the client API. Nothing here re-implements the interface; it feeds it.
 *
 * <p>Screens that are not wired yet answer {@code 501} with a readable reason instead of pretending:
 * a half-implemented feature that returns an empty list looks like a bug in the interface.
 */
public final class PanelServlet extends HttpServlet implements AutoCloseable {

    private static final String SESSION_COOKIE = "pterodactyl_session";
    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    /**
     * Nulls are written, not dropped: the interface decides its own state with comparisons like
     * {@code status !== null}, and an absent field is {@code undefined} in JavaScript - which is not null, and
     * which put every server screen behind a "Restoring from Backup" overlay until this line said so.
     */
    private static final Gson GSON = new com.google.gson.GsonBuilder().serializeNulls().create();

    private final Core core;
    private final CoreConfig config;
    private final UserStore users;
    private final GrantStore grants;
    private final InviteStore invites;
    private final ActivityLog activity;
    private final SoftwareCatalog software;
    private final Backups backups;
    private final java.util.Map<String, String> installing = new java.util.concurrent.ConcurrentHashMap<>();
    private final PanelTokens tokens;
    private final Authorizer authorizer;
    private final WebAssets assets;
    private final String shell;
    private final Duration sessionLifetime;
    private final byte[] panelSecret;
    private final java.util.Map<String, long[]> diskCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** The databases this core has allocated; the file is the record, the code is the truth. */
    private final Databases databases;
    /** The MySQL connection, built the first time a database is asked for unless a caller handed one in. */
    private MySqlAdmin mysqlHost;
    /**
     * The MariaDB this core runs itself, or null when it is pointed at somebody else's host. Built from
     * the configuration, and idle until a database is actually asked for.
     */
    private final LocalMariaDb localDatabase;

    /**
     * When this panel last answered a request.
     *
     * <p>Read by the memory trimmer: a panel nobody has asked for anything in minutes can give back the heap it
     * is holding without costing anybody a pause.
     */
    private volatile long lastRequestAt = System.currentTimeMillis();

    /** When this panel last answered a request. */
    public long lastRequestAt() {
        return lastRequestAt;
    }
    private static final long DISK_CACHE_MILLIS = 60_000L;
    private static final Duration WEBSOCKET_TOKEN_LIFETIME = Duration.ofMinutes(15);

    /** Long enough to open the authenticator app; short enough that an interrupted sign-in just dies. */
    private static final Duration CONFIRMATION_LIFETIME = Duration.ofMinutes(5);

    /** How long a password reset link stays usable. */
    private static final Duration RESET_LIFETIME = Duration.ofMinutes(30);

    /** The secret offered by the setup screen, kept in memory until a code proves the app was added. */
    private final java.util.Map<String, String> pendingTwoFactor = new java.util.concurrent.ConcurrentHashMap<>();

    /** Encrypts two-factor secrets at rest; the key is derived from the panel's own secret. */
    private final SecretBox secretBox;

    /** Plugins and mods, from the catalogue that needs no API key. */
    private final Marketplace marketplace;

    /** The schedules an operator has set, and the runner that fires them. */
    private final Schedules schedules;

    /**
     * The keys scripts present instead of a browser session. They arrive on the same port, in the same
     * {@code /api/client} surface: one listener, one thing to secure, and the token itself says whether
     * this is a person's browser or a script.
     */
    private final ApiKeys apiKeys;

    /** Modpacks: a whole server described by somebody else's manifest. */
    private final Modpacks modpacks;

    /**
     * Replacing this core with another jar while it runs. Wired by the launcher, which is the only thing that
     * knows about the listener, the jar and the process - and never called before that wiring exists.
     */
    public interface CoreUpdater {

        /** Why a jar cannot become this core, or null when it can. */
        Refusal refuse(String file);

        net.hydra.core.HotUpdate.Outcome update(String file, java.util.function.Consumer<String> log);
    }

    /** A jar the panel will not hand itself over to, with the answer the client deserves. */
    public record Refusal(int status, String type, String detail) {
    }

    private volatile CoreUpdater coreUpdater;

    public void onCoreUpdate(CoreUpdater updater) {
        this.coreUpdater = updater;
    }

    /**
     * The newest release of this core, when the launcher knows where it is published. Wired like the updater,
     * because it is optional: a core started without it simply has nothing to say about newer versions.
     */
    private volatile net.hydra.core.Updates updates;

    public void onUpdates(net.hydra.core.Updates check) {
        this.updates = check;
    }

    /**
     * The plans that have been read but not yet installed, so the warning an operator is shown and the thing
     * that then runs are the same pack - and so the archive is not downloaded twice.
     */
    private final Map<String, Planned> plannedPacks = new java.util.concurrent.ConcurrentHashMap<>();

    /** Per-key request budget, so one runaway script cannot spend the panel's whole attention. */
    private final ApiRateLimiter rateLimiter = new ApiRateLimiter(240, Duration.ofMinutes(1));

    /** Where the key a request presented is kept, so one request resolves it once. */
    private static final String API_KEY_ATTRIBUTE = "hydra.apiKey";

    /** Marks a request as already checked for a key, including when there was none. */
    private static final String API_KEY_RESOLVED = "hydra.apiKeyResolved";

    public PanelServlet(Core core, CoreConfig config, UserStore users, GrantStore grants, InviteStore invites,
                        ActivityLog activity, SoftwareCatalog software, Backups backups, PanelTokens tokens,
                        Authorizer authorizer,
                        WebAssets assets, Duration sessionLifetime, byte[] panelSecret, Marketplace marketplace,
                        Schedules schedules) {
        this(core, config, users, grants, invites, activity, software, backups, tokens, authorizer, assets,
                sessionLifetime, panelSecret, marketplace, schedules,
                new ApiKeys(Path.of("runtime").resolve("api-keys.json")));
    }

    public PanelServlet(Core core, CoreConfig config, UserStore users, GrantStore grants, InviteStore invites,
                        ActivityLog activity, SoftwareCatalog software, Backups backups, PanelTokens tokens,
                        Authorizer authorizer,
                        WebAssets assets, Duration sessionLifetime, byte[] panelSecret, Marketplace marketplace,
                        Schedules schedules, ApiKeys apiKeys) {
        this(core, config, users, grants, invites, activity, software, backups, tokens, authorizer, assets,
                sessionLifetime, panelSecret, marketplace, schedules, apiKeys, (Modpacks) null);
    }

    public PanelServlet(Core core, CoreConfig config, UserStore users, GrantStore grants, InviteStore invites,
                        ActivityLog activity, SoftwareCatalog software, Backups backups, PanelTokens tokens,
                        Authorizer authorizer,
                        WebAssets assets, Duration sessionLifetime, byte[] panelSecret, Marketplace marketplace,
                        Schedules schedules, ApiKeys apiKeys, Modpacks modpacks) {
        this(core, config, users, grants, invites, activity, software, backups, tokens, authorizer, assets,
                sessionLifetime, panelSecret, marketplace, schedules, apiKeys, modpacks, null);
    }

    /**
     * @param mySqlHost the MySQL connection to use, or null to build one from the configuration the first time
     *                  a database is asked for. A test hands one in so the panel's contract can be exercised
     *                  without a database server; production always passes null. A test that hands one in also
     *                  turns local mode off, because what it is testing is the panel and not the server.
     */
    public PanelServlet(Core core, CoreConfig config, UserStore users, GrantStore grants, InviteStore invites,
                        ActivityLog activity, SoftwareCatalog software, Backups backups, PanelTokens tokens,
                        Authorizer authorizer,
                        WebAssets assets, Duration sessionLifetime, byte[] panelSecret, Marketplace marketplace,
                        Schedules schedules, ApiKeys apiKeys, Modpacks modpacks, MySqlAdmin mySqlHost) {
        this.mysqlHost = mySqlHost;
        this.core = core;
        this.config = config;
        this.users = users;
        this.grants = grants;
        this.invites = invites;
        this.activity = activity;
        this.software = software;
        this.backups = backups;
        this.tokens = tokens;
        this.authorizer = authorizer;
        this.assets = assets;
        this.sessionLifetime = sessionLifetime;
        this.panelSecret = panelSecret.clone();
        this.secretBox = new SecretBox(this.panelSecret);
        this.databases = new Databases(core.root().resolve("runtime").resolve("databases.json"), this.secretBox);
        this.localDatabase = mySqlHost == null && config.database().isLocal()
                ? LocalMariaDb.overHttp(core.root(), config.database(), this.secretBox)
                : null;
        if (this.localDatabase != null) {
            // A local database is a daemon of its own, so it runs only while something needs it: a server that has
            // databases and is running, or a database operation that happened recently. Stopping it costs one slow
            // first query afterwards, because everything that talks to it goes through admin(), which starts it.
            this.localDatabase.watchIdle(java.time.Duration.ofMinutes(5), () -> core.instances().stream().anyMatch(
                    instance -> core.runtime(instance.id()).map(runtime -> runtime.state().isRunning()).orElse(false)
                            && this.databases.all().stream()
                                    .anyMatch(database -> instance.id().equals(database.instanceId()))));
        }
        this.marketplace = marketplace;
        this.schedules = schedules == null ? new Schedules(java.nio.file.Path.of("runtime/schedules.json")) : schedules;
        this.apiKeys = apiKeys == null ? new ApiKeys(Path.of("runtime").resolve("api-keys.json")) : apiKeys;
        this.modpacks = modpacks == null
                ? new Modpacks(url -> {
                    throw new java.io.IOException("this panel has no catalogue for modpacks");
                }, marketplace, new CurseForge((url, key) -> {
                    throw new java.io.IOException("this panel has no catalogue for CurseForge");
                }), Path.of("runtime").resolve("modpacks"))
                : modpacks;
        this.shell = new String(assets.read("shell.html"), StandardCharsets.UTF_8);
    }

    /**
     * Installs run here rather than on a thread bolted on per request. A panel that is closing has to
     * be able to stop them: an install left running writes into a server directory that may already be
     * gone, and holds the volume against being packed up or deleted.
     */
    private final java.util.concurrent.ExecutorService installs =
            java.util.concurrent.Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "hydra-install-" + INSTALL_THREADS.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });

    private static final java.util.concurrent.atomic.AtomicInteger INSTALL_THREADS =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Stops accepting installs, waits for the ones in flight, and reports whether they stopped. */
    @Override
    public void close() {
        try {
            installs.shutdownNow();
            try {
                if (!installs.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("an install did not stop within 30 seconds of the panel closing");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for installs to stop", e);
            }
        } finally {
            // However the installs went, the database server this core started is not something to leave
            // running behind a panel that is closing.
            if (localDatabase != null) {
                localDatabase.close();
            }
        }
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        lastRequestAt = System.currentTimeMillis();
        String path = Optional.ofNullable(request.getRequestURI()).orElse("/");
        try {
            if (path.startsWith("/assets/") || path.startsWith("/favicons/")) {
                serveAsset(response, path);
                return;
            }
            if (path.equals("/sanctum/csrf-cookie")) {
                issueCsrfCookie(request, response);
                return;
            }
            if (path.equals("/auth/login") && "POST".equals(request.getMethod())) {
                login(request, response);
                return;
            }
            if (path.equals("/auth/logout")) {
                logout(request, response);
                return;
            }
            if (path.equals("/auth/register")) {
                register(request, response);
                return;
            }
            if (path.equals("/auth/password") && "POST".equals(request.getMethod())) {
                requestPasswordReset(request, response);
                return;
            }
            if (path.equals("/auth/password/reset") && "POST".equals(request.getMethod())) {
                performPasswordReset(request, response);
                return;
            }
            // Both of these used to be screens of ours. They are dialogs now, in the interface, where the rest
            // of its confirmations live - so an old link lands on the screen that can open the dialog rather
            // than on a page nobody asked for.
            if (path.equals("/new-server")) {
                response.setStatus(302);
                response.setHeader("Location", "/?new-server=1");
                return;
            }
            if (path.equals("/servers")) {
                serversPage(request, response);
                return;
            }
            if (path.equals("/admin")) {
                // A browser is sent into the panel application, to the section its own header links to: the screen is
                // rendered there, out of the interface's own components, because their stylesheets are shipped inside
                // their JavaScript and a page of ours could never share their look. Anything that is not a browser -
                // a script, a link checker - still gets the server-rendered page below, which is also what makes this
                // section readable with JavaScript turned off.
                String accepts = request.getHeader("Accept");
                if (accepts != null && accepts.contains("text/html")) {
                    response.setStatus(302);
                    response.setHeader("Location", "/?hydra-admin=1");
                    return;
                }
                adminPage(request, response);
                return;
            }
            if (path.startsWith("/delete-server/")) {
                // Who, before what: whether a server exists is not something to tell a stranger.
                Optional<PanelTokens.Session> who = session(request);
                if (who.isEmpty()) {
                    response.setStatus(302);
                    response.setHeader("Location", "/auth/login");
                    return;
                }
                String wanted = java.net.URLDecoder.decode(path.substring("/delete-server/".length()),
                        StandardCharsets.UTF_8);
                boolean known = who.orElseThrow().isAdmin() && core.instances().stream()
                        .anyMatch(instance -> instance.id().equals(wanted));
                response.setStatus(302);
                response.setHeader("Location", known
                        ? "/server/" + java.net.URLEncoder.encode(wanted, StandardCharsets.UTF_8) + "/settings"
                        : "/servers");
                return;
            }
            if (path.equals("/marketplace")) {
                marketplacePage(request, response);
                return;
            }
            if (path.equals("/auth/login/checkpoint")) {
                loginCheckpoint(request, response);
                return;
            }
            if (path.startsWith("/api/")) {
                if (path.equals("/api/client/files/download") || path.equals("/api/client/files/upload")) {
                    signedTransfer(request, response, path);
                    return;
                }
                clientApi(request, response, path);
                return;
            }
            renderShell(request, response, path);
        } catch (RuntimeException e) {
            fail(response, 500, "InternalError", "the panel could not handle this request: " + e.getMessage());
        }
    }

    private void serveAsset(HttpServletResponse response, String path) throws IOException {
        byte[] content = assets.read(path);
        if (content == null) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(contentType(path));
        response.setHeader("Cache-Control", "public, max-age=86400");
        response.setContentLength(content.length);
        response.getOutputStream().write(content);
    }

    private static String contentType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (lower.endsWith(".woff2")) {
            return "font/woff2";
        }
        if (lower.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (lower.endsWith(".json") || lower.endsWith(".xml")) {
            return "application/json; charset=utf-8";
        }
        return "application/octet-stream";
    }

    /**
     * Laravel Sanctum's cookie endpoint: the interface calls it before any state-changing request
     * and its HTTP client then mirrors the cookie into a header on every call.
     */
    private void issueCsrfCookie(HttpServletRequest request, HttpServletResponse response) {
        String value = newCsrfToken();
        Cookie cookie = new Cookie(CSRF_COOKIE, value);
        cookie.setPath("/");
        cookie.setHttpOnly(false);
        cookie.setAttribute("SameSite", "Lax");
        if (request.isSecure()) {
            cookie.setSecure(true);
        }
        response.addCookie(cookie);
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    private void login(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonObject body;
        try {
            body = JsonParser.parseString(readBody(request)).getAsJsonObject();
        } catch (RuntimeException e) {
            fail(response, 422, "InvalidRequestException", "the login request could not be read");
            return;
        }
        String username = body.has("user") ? body.get("user").getAsString() : "";
        String password = body.has("password") ? body.get("password").getAsString() : "";

        // The username is the identifier. An email is only ever an alternative when the operator has
        // turned email on in the configuration.
        Optional<UserStore.User> user = users.byIdentifier(username, config.email().enabled());
        if (user.isEmpty() || !users.verify(user.orElseThrow(), password)) {
            fail(response, 422, "InvalidCredentialsException", "These credentials do not match our records.");
            return;
        }
        UserStore.User who = user.orElseThrow();
        // The password was right; the sign-in is not finished until the second factor is answered. No
        // session is issued here - the confirmation token says only "this password was correct".
        if (who.hasTwoFactor()) {
            String confirmation = tokens.issueConfirmation(who.id(), System.currentTimeMillis(), CONFIRMATION_LIFETIME);
            activity.record("user:auth.password", "Password accepted; a two-factor code is required",
                    actorOf(who, request), "", Map.of());
            JsonObject data = new JsonObject();
            data.addProperty("complete", false);
            data.addProperty("confirmation_token", confirmation);
            JsonObject answer = new JsonObject();
            answer.add("data", data);
            json(response, 200, answer);
            return;
        }
        establishSession(response, request, who);
    }

    /** The second step of a sign-in: a code from the app, or one of the recovery codes. */
    private void loginCheckpoint(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonObject body;
        try {
            body = JsonParser.parseString(readBody(request)).getAsJsonObject();
        } catch (RuntimeException e) {
            fail(response, 422, "InvalidRequestException", "the two-factor request could not be read");
            return;
        }
        Optional<String> pending = tokens.verifyConfirmation(string(body, "confirmation_token", ""),
                System.currentTimeMillis());
        if (pending.isEmpty()) {
            fail(response, 422, "TwoFactorAuthFailedException",
                    "This sign-in attempt has expired; start again.");
            return;
        }
        UserStore.User who = users.byId(pending.orElseThrow()).orElse(null);
        if (who == null || !who.hasTwoFactor()) {
            fail(response, 422, "TwoFactorAuthFailedException",
                    "This sign-in attempt is no longer valid; start again.");
            return;
        }
        String code = string(body, "authentication_code", "").trim();
        String recovery = string(body, "recovery_token", "");
        boolean accepted = false;
        if (!code.isEmpty()) {
            accepted = matchesAuthenticator(who, code);
        }
        if (!accepted && !recovery.isBlank()) {
            accepted = users.consumeRecoveryCode(who.id(), recovery);
            if (accepted) {
                activity.record("user:two-factor.recovery", "Signed in with a recovery code",
                        actorOf(who, request), "", Map.of());
            }
        }
        if (!accepted) {
            activity.record("user:two-factor.failed", "A two-factor code was not accepted",
                    actorOf(who, request), "", Map.of());
            fail(response, 422, "TwoFactorAuthFailedException",
                    "That code is not valid. Check the clock on your device and try again.");
            return;
        }
        establishSession(response, request, who);
    }

    /** True when the code matches the account's secret, allowing for a clock that is one step out. */
    private boolean matchesAuthenticator(UserStore.User who, String code) {
        try {
            return Totp.verify(Totp.fromBase32(secretBox.open(who.twoFactorSecret())), code,
                    System.currentTimeMillis() / 1000L, 1);
        } catch (IllegalArgumentException e) {
            // The secret cannot be read back, which means the panel's secret file changed. Recovery codes
            // still work, so the account is not locked out, and the reason is worth knowing.
            return false;
        }
    }

    /** Issues the session and answers in the shape the interface's login form expects. */
    private void establishSession(HttpServletResponse response, HttpServletRequest request, UserStore.User who)
            throws IOException {
        String token = tokens.issue(who, System.currentTimeMillis());
        activity.record("user:auth.login", "Signed in", actorOf(who, request), "", Map.of());
        Cookie cookie = new Cookie(SESSION_COOKIE, token);
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setAttribute("SameSite", "Lax");
        cookie.setMaxAge((int) sessionLifetime.toSeconds());
        if (request.isSecure()) {
            cookie.setSecure(true);
        }
        response.addCookie(cookie);
        JsonObject data = new JsonObject();
        data.addProperty("complete", true);
        data.addProperty("intended", "/");
        JsonObject answer = new JsonObject();
        answer.add("data", data);
        json(response, 200, answer);
    }

    private void logout(HttpServletRequest request, HttpServletResponse response) {
        Cookie cookie = new Cookie(SESSION_COOKIE, "");
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setAttribute("SameSite", "Lax");
        cookie.setMaxAge(0);
        response.addCookie(cookie);
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }


    /**
     * Starts a password reset: a link is mailed, and the answer says nothing about whether the account
     * exists. Anything else turns the reset form into a way to enumerate who has an account here.
     */
    private void requestPasswordReset(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonObject body = body(request);
        String typed = string(body, "email", "").trim();
        if (config.email().isDisabled()) {
            fail(response, 422, "InvalidRequestException",
                    "This panel has no email addresses: ask the panel owner to reset your password.");
            return;
        }
        if (!config.email().canSendMail()) {
            fail(response, 422, "InvalidRequestException",
                    "No mail server is configured on this panel: ask the panel owner to reset your password.");
            return;
        }
        if (config.panelUrl().isBlank()) {
            fail(response, 422, "InvalidRequestException",
                    "This panel does not know its own address (panelUrl), so a reset link cannot be built.");
            return;
        }
        Optional<UserStore.User> account = users.byIdentifier(typed, true);
        if (account.isPresent() && !account.orElseThrow().email().isBlank()) {
            UserStore.User who = account.orElseThrow();
            String token = tokens.issueReset(who.id(), who.passwordHash(), System.currentTimeMillis(),
                    RESET_LIFETIME);
            // The link is built from the configured panel address, never from the request's Host header: a
            // forged Host would otherwise put an attacker's address in a mail we send.
            String link = config.panelUrl() + "/auth/password/reset/" + token;
            try {
                new SmtpMailer(config.email().smtp()).send(who.email(),
                        EmailTemplates.passwordReset(who.username(), link, (int) RESET_LIFETIME.toMinutes()));
                activity.record("user:password.reset-requested", "Asked for a password reset",
                        actorOf(who, request), "", Map.of());
            } catch (IOException e) {
                activity.record("user:password.reset-failed",
                        "A reset link could not be sent: " + e.getMessage(), actorOf(who, request), "", Map.of());
                fail(response, 502, "MailFailedException",
                        "The reset link could not be sent: " + e.getMessage());
                return;
            }
        }
        JsonObject answer = new JsonObject();
        answer.addProperty("status", "If an account with that name exists, a reset link has been sent.");
        json(response, 200, answer);
    }

    /** Finishes a reset with the token from the mail. The token works once, because it dies with the password. */
    private void performPasswordReset(HttpServletRequest request, HttpServletResponse response) throws IOException {
        JsonObject body = body(request);
        Optional<PanelTokens.Reset> pending = tokens.verifyReset(string(body, "token", ""),
                System.currentTimeMillis());
        if (pending.isEmpty()) {
            fail(response, 422, "InvalidResetTokenException", "This password reset link is invalid or expired.");
            return;
        }
        UserStore.User who = users.byId(pending.orElseThrow().userId()).orElse(null);
        if (who == null || !pending.orElseThrow().passwordFingerprint()
                .equals(PanelTokens.fingerprint(who.passwordHash()))) {
            fail(response, 422, "InvalidResetTokenException", "This password reset link is invalid or expired.");
            return;
        }
        String password = string(body, "password", "");
        String confirmation = string(body, "password_confirmation", password);
        if (!password.equals(confirmation)) {
            fail(response, 422, "InvalidRequestException", "The two passwords do not match.");
            return;
        }
        try {
            users.changePassword(who.id(), password);
        } catch (IllegalArgumentException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        activity.record("user:password.reset", "Reset their password from an email link", actorOf(who, request),
                "", Map.of());
        JsonObject answer = new JsonObject();
        answer.addProperty("send_to_login", true);
        answer.addProperty("redirect_to", (String) null);
        json(response, 200, answer);
    }

    /**
     * Registration, by invitation only.
     *
     * <p>The panel this interface belongs to has no way for a person to sign themselves up: its
     * accounts are made by an administrator. Ours are made by whoever holds a code the owner issued
     * - the account is created, the code is spent, and whatever the code grants (which servers, what
     * may be done on them) is applied before the person ever sees the dashboard.
     */    private void register(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())) {
            registrationPage(response, parameter(request, "invite", ""));
            return;
        }
        if (!"POST".equals(request.getMethod())) {
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
            return;
        }
        if (!csrfMatches(request)) {
            fail(response, 419, "CsrfTokenMismatchException", "Your session has expired. Please refresh the page.");
            return;
        }
        JsonObject body;
        try {
            body = body(request);
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", "the request could not be read");
            return;
        }
        String code = string(body, "code", "").trim();
        String username = string(body, "username", "").trim();
        String emailed = string(body, "email", "").trim();
        String password = string(body, "password", "");
        if (config.email().isDisabled() && !emailed.isEmpty()) {
            fail(response, 422, "InvalidRequestException",
                    "This panel does not use email addresses; an account is identified by its username.");
            return;
        }
        String email = config.email().enabled() ? emailed : "";

        // The code is spent first: a refused registration must not burn an invitation, and a
        // successful one must not be able to be replayed by a second request.
        InviteStore.Invite spent;
        try {
            spent = invites.consume(code, System.currentTimeMillis());
        } catch (IllegalArgumentException e) {
            fail(response, 422, "InvalidInviteException", e.getMessage());
            return;
        }
        UserStore.User created;
        try {
            created = users.create(username, email, password, UserStore.Role.USER);
        } catch (IllegalArgumentException | IOException e) {
            // Put the invitation back: the attempt failed for a reason that has nothing to do with it.
            try {
                invites.giveBack(spent.code());
            } catch (IOException ignored) {
                // The code stays spent; the operator can issue another one.
            }
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        try {
            for (String instanceId : spent.instanceIds()) {
                if (core.instances().stream().anyMatch(instance -> instance.id().equals(instanceId))) {
                    grants.grant(created.id(), instanceId, spent.permissions());
                }
            }
        } catch (IOException e) {
            fail(response, 500, "InternalError", "the invitation could not be applied: " + e.getMessage());
            return;
        }
        activity.record("user:auth.register", "Registered with an invitation",
                new ActivityLog.Actor(created.id(), created.username(), created.email(), ipOf(request), false), "",
                Map.of());

        Cookie cookie = new Cookie(SESSION_COOKIE, tokens.issue(created, System.currentTimeMillis()));
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setAttribute("SameSite", "Lax");
        cookie.setMaxAge((int) sessionLifetime.toSeconds());
        response.addCookie(cookie);

        JsonObject answer = new JsonObject();
        answer.addProperty("redirect", "/");
        json(response, 200, answer);
    }

    /**
     * One version of one provider: the build that would be installed, and whether a stable one exists yet.
     *
     * <p>The picker asks this so it can say "no stable build of 26.4 is published yet; build 71 is what would be
     * installed" before anything is fetched, rather than letting an experimental build arrive unannounced.
     */
    private void softwareVersionInfo(HttpServletResponse response, PanelTokens.Session who, String path)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can install server software.");
            return;
        }
        String rest = path.substring("/api/client/software/".length());
        int marker = rest.indexOf("/versions/");
        String provider = marker < 0 ? "" : rest.substring(0, marker);
        String version = marker < 0 ? "" : rest.substring(marker + "/versions/".length());
        if (provider.isBlank() || version.isBlank()) {
            fail(response, 422, "InvalidRequestException", "name a provider and a version");
            return;
        }
        JsonObject answer = new JsonObject();
        answer.addProperty("object", "software_version");
        answer.addProperty("provider", provider);
        answer.addProperty("version", version);
        try {
            Software resolved = software.resolve(provider, version, "");
            answer.addProperty("build", resolved.buildId());
            answer.addProperty("minimum_java", resolved.minimumJava());
            answer.addProperty("stable_build", software.stableBuild(provider, version)
                    && !("neoforge".equals(resolved.provider()) && resolved.buildId().contains("-beta")));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(response, 503, "ServiceUnavailableException", "the request was interrupted");
            return;
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException", e.getMessage());
            return;
        }
        json(response, 200, answer);
    }

    /**
     * The invitation page. The panel's own interface has no registration screen to reuse, so this one
     * is ours: the same dark palette, the same fonts, and one field the panel never needed - the code.
     */
    private void registrationPage(HttpServletResponse response, String invite) throws IOException {
        String prefill = invite.replace("\"", "").replace("<", "").replace(">", "");
        String html = """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                    <meta charset="utf-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <meta name="robots" content="noindex">
                    <title>Register</title>
                    <link rel="shortcut icon" href="/favicons/favicon.ico">
                    <style>
                        :root { color-scheme: dark; }
                        body { margin: 0; min-height: 100vh; display: flex; align-items: center;
                               justify-content: center; background: #171717; color: #e5e5e5;
                               font-family: 'IBM Plex Sans', system-ui, -apple-system, sans-serif; }
                        .card { width: 100%; max-width: 26rem; padding: 2rem; }
                        h1 { font-size: 1.5rem; margin: 0 0 .25rem; }
                        p.lead { color: #a3a3a3; margin: 0 0 1.5rem; font-size: .875rem; }
                        label { display: block; font-size: .75rem; text-transform: uppercase;
                                letter-spacing: .05em; color: #a3a3a3; margin: 1rem 0 .35rem; }
                        input { width: 100%; box-sizing: border-box; padding: .6rem .75rem; border-radius: .25rem;
                                background: #262626; border: 1px solid #404040; color: #e5e5e5; font-size: .95rem; }
                        input:focus { outline: none; border-color: #2563eb; }
                        button { width: 100%; margin-top: 1.5rem; padding: .7rem 1rem; border: 0;
                                 border-radius: .25rem; background: #2563eb; color: white; font-size: 1rem;
                                 font-weight: 600; cursor: pointer; }
                        button:disabled { opacity: .6; cursor: progress; }
                        .error { margin-top: 1rem; padding: .75rem; border-radius: .25rem;
                                 background: #7f1d1d; color: #fecaca; font-size: .875rem; display: none; }
                        .foot { margin-top: 1.5rem; font-size: .875rem; color: #a3a3a3; text-align: center; }
                        a { color: #60a5fa; }
                    </style>
                </head>
                <body>
                    <form class="card" id="register">
                        <h1>Create an account</h1>
                        <p class="lead">Registration needs an invitation code from the panel owner.</p>
                        <label for="code">Invitation code</label>
                        <input id="code" name="code" autocomplete="off" required value="{{INVITE}}">
                        <label for="username">Username</label>
                        <input id="username" name="username" autocomplete="username" required minlength="3">
                        {{EMAIL_FIELD}}
                        <label for="password">Password</label>
                        <input id="password" name="password" type="password" autocomplete="new-password"
                               required minlength="8">
                        <button type="submit" id="submit">Create account</button>
                        <div class="error" id="error"></div>
                        <div class="foot">Already have an account? <a href="/auth/login">Sign in</a></div>
                    </form>
                    <script>
                        document.getElementById('register').addEventListener('submit', async (event) => {
                            event.preventDefault();
                            const button = document.getElementById('submit');
                            const error = document.getElementById('error');
                            error.style.display = 'none';
                            button.disabled = true;
                            try {
                                if (!document.cookie.match(/(?:^|; )XSRF-TOKEN=/)) {
                                    await fetch('/sanctum/csrf-cookie', { credentials: 'same-origin' });
                                }
                                const response = await fetch('/auth/register', {
                                    method: 'POST',
                                    headers: {
                                        'Content-Type': 'application/json',
                                        'X-XSRF-TOKEN': decodeURIComponent((document.cookie.match(
                                            /(?:^|; )XSRF-TOKEN=([^;]*)/) || ['', ''])[1]),
                                    },
                                    body: JSON.stringify({
                                        code: document.getElementById('code').value,
                                        username: document.getElementById('username').value,
                                        email: document.getElementById('email')?.value || '',
                                        password: document.getElementById('password').value,
                                    }),
                                });
                                const payload = await response.json().catch(() => ({}));
                                if (response.ok && payload.redirect) {
                                    window.location.href = payload.redirect;
                                    return;
                                }
                                error.textContent = (payload.errors && payload.errors[0] && payload.errors[0].detail)
                                    || 'Registration failed.';
                                error.style.display = 'block';
                            } catch (failure) {
                                error.textContent = 'Registration failed: ' + failure.message;
                                error.style.display = 'block';
                            } finally {
                                button.disabled = false;
                            }
                        });
                    </script>
                </body>
                </html>
                """.replace("{{INVITE}}", prefill)
                .replace("{{EMAIL_FIELD}}", emailField());
        response.setStatus(200);
        response.setContentType("text/html; charset=utf-8");
        response.setCharacterEncoding("UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write(html);
        writer.flush();
    }

    private void clientApi(HttpServletRequest request, HttpServletResponse response, String path) throws IOException {
        Optional<ApiKeys.Check> key = presentedKey(request);
        if (key.isPresent() && !key.orElseThrow().addressAllowed()) {
            ApiKeys.Check blocked = key.orElseThrow();
            activity.record("auth:ip-blocked", "An API key was used from an address it does not allow",
                    actorForKey(blocked, request), "", Map.of("identifier", blocked.key().identifier()));
            fail(response, 403, "AccessDeniedHttpException", "This IP address (" + ipOf(request)
                    + ") does not have permission to access the API using these credentials.");
            return;
        }
        if (key.isPresent() && !rateLimiter.allow(key.orElseThrow().key().identifier(), System.currentTimeMillis())) {
            response.setHeader("Retry-After", "60");
            fail(response, 429, "TooManyRequestsHttpException",
                    "This API key has made too many requests; try again in a minute.");
            return;
        }
        Optional<PanelTokens.Session> session = session(request);
        if (session.isEmpty()) {
            fail(response, 401, "AuthenticationException", "Unauthenticated.");
            return;
        }
        // A cookie session is a browser and needs the CSRF header; a key in an Authorization header is
        // something a browser cannot be made to send on its own, so it carries no such risk.
        if (key.isEmpty() && !"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                && !csrfMatches(request)) {
            fail(response, 419, "CsrfTokenMismatchException", "Your session has expired. Please refresh the page.");
            return;
        }
        PanelTokens.Session who = session.orElseThrow();
        if (key.isPresent() && isCredentialPath(path)) {
            // A stolen key must not be able to outlive its revocation: it cannot change the password,
            // the two-factor settings, the address on the account, or mint and remove other keys.
            fail(response, 403, "AccessDeniedHttpException",
                    "API keys cannot be used on account credentials; sign in to the panel to do that.");
            return;
        }

        switch (path) {
            case "/api/client" -> json(response, 200, serverList(who, request));
            case "/api/client/permissions" -> json(response, 200, systemPermissions());
            case "/api/client/modpacks/search" -> modpackSearch(request, response, who);
            case "/api/client/modpacks/plan" -> modpackPreview(request, response, who);
            case "/api/client/system/update" -> systemUpdate(request, response, who);
            case "/api/client/system/updates" -> systemUpdates(request, response, who);
            case "/api/client/backups/orphans" -> deleteOrphanBackups(response, who, request);
            case "/api/client/databases/engines" -> databaseEngines(response, who);
            case "/api/client/admin" -> {
                if (!who.isAdmin()) {
                    fail(response, 403, "AccessDeniedHttpException", "Only an administrator may see everything"
                            + " this core runs and has handed out.");
                    return;
                }
                adminOverview(response);
            }
            case "/api/client/databases/orphans" -> deleteOrphanDatabases(response, who, request);
            case "/api/client/invites" -> invitesApi(request, response, who);
            case "/api/client/account" -> json(response, 200, account(who));
            case "/api/client/account/api-keys" -> {
                if ("GET".equals(request.getMethod())) {
                    listApiKeys(response, who);
                } else if ("POST".equals(request.getMethod())) {
                    createApiKey(request, response, who);
                } else {
                    fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                }
            }
            case "/api/client/account/password", "/api/client/account/email" -> {
                if (!"PUT".equals(request.getMethod())) {
                    fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                    return;
                }
                if (path.endsWith("/password")) {
                    changePassword(response, who, body(request));
                } else {
                    changeEmail(response, who, body(request));
                }
            }
            case "/api/client/account/two-factor" -> {
                if ("GET".equals(request.getMethod())) {
                    twoFactorSetup(response, who);
                } else if ("POST".equals(request.getMethod())) {
                    enableTwoFactor(response, request, who, body(request));
                } else {
                    fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                }
            }
            case "/api/client/account/two-factor/disable" -> {
                if (!"POST".equals(request.getMethod())) {
                    fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                    return;
                }
                disableTwoFactor(response, request, who, body(request));
            }
            case "/api/client/account/activity" -> json(response, 200, activityPage(request,
                    limit -> activity.forActor(who.userId(), limit)));
            case "/api/client/software" -> {
                if (!who.isAdmin()) {
                    fail(response, 403, "AccessDeniedHttpException", "Only an administrator can install software.");
                    return;
                }
                JsonArray choices = new JsonArray();
                for (SoftwareCatalog.Choice choice : SoftwareCatalog.choices()) {
                    JsonObject item = new JsonObject();
                    item.addProperty("id", choice.id());
                    item.addProperty("name", choice.name());
                    item.addProperty("note", choice.note());
                    if (isProxyProvider(choice.id())) {
                        item.addProperty("port", config.primaryPort());
                    }
                    choices.add(item);
                }
                JsonObject answer = new JsonObject();
                answer.addProperty("object", "list");
                answer.add("data", choices);
                json(response, 200, answer);
            }
            default -> {
                if (path.startsWith("/api/client/modpacks/") && path.endsWith("/versions")) {
                    modpackReleases(request, response, who, path);
                } else if (path.startsWith("/api/client/account/api-keys/") && "DELETE".equals(request.getMethod())) {
                    revokeApiKey(request, response, who, path.substring("/api/client/account/api-keys/".length()));
                } else if (path.startsWith("/api/client/software/") && path.contains("/versions/")) {
                    softwareVersionInfo(response, who, path);
                } else if (path.startsWith("/api/client/software/") && path.endsWith("/versions")) {
                    softwareVersions(response, who, path);
                } else if (path.equals("/api/client/servers") && !"GET".equals(request.getMethod())) {
                    createServer(request, response, who);
                } else if (path.startsWith("/api/client/servers/")) {
                    serversApi(request, response, path, who);
                } else {
                    fail(response, 501, "NotImplementedException",
                            "this part of the interface is not wired to the core yet: " + path);
                }
            }
        }
    }

    /** The Minecraft versions one provider serves, for the install form. */
    private void softwareVersions(HttpServletResponse response, PanelTokens.Session who, String path)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can install software.");
            return;
        }
        String provider = path.substring("/api/client/software/".length(), path.length() - "/versions".length());
        try {
            JsonArray versions = new JsonArray();
            List<String> offered = software.minecraftVersions(provider);
            offered.forEach(versions::add);
            JsonObject answer = new JsonObject();
            answer.addProperty("object", "list");
            answer.add("data", versions);
            answer.addProperty("default_version", software.defaultVersion(provider, offered));
            json(response, 200, answer);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            fail(response, 502, "ProviderUnavailableException",
                    "the provider could not be reached: " + e.getMessage());
        }
    }

    /**
     * Creates a server and starts installing its core.
     *
     * <p>The install runs in the background: a 50 MB download must not hold an HTTP request open,
     * and the operator has to be able to watch it in the server's console. The instance exists
     * immediately, marked as installing until the jar verifies.
     */
    private void createServer(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can create servers.");
            return;
        }
        if (!"POST".equals(request.getMethod())) {
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
            return;
        }
        JsonObject body;
        try {
            body = body(request);
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        String id = string(body, "id", "").trim();
        if (!net.hydra.core.InstanceStore.isValidId(id)) {
            fail(response, 422, "ValidationException",
                    "Use 1 to 36 lowercase letters, digits, underscores or hyphens. Start with a letter or digit.");
            return;
        }
        if (installs.isShutdown()) {
            fail(response, 503, "ServiceUnavailableException", "The panel is shutting down.");
            return;
        }
        // A modpack is a whole server described by somebody else: its loader and its Minecraft version come
        // from the pack, not from what the operator picked, because the pack is what decides whether it runs.
        JsonObject pack = body.has("modpack") && body.get("modpack").isJsonObject()
                ? body.getAsJsonObject("modpack") : null;
        boolean packConfirmed = body.has("confirmed") && body.get("confirmed").getAsBoolean();
        Modpacks.Plan packPlan = null;
        if (pack != null) {
            Optional<Modpacks.Source> packSource = Modpacks.Source.of(string(pack, "source", ""));
            String packProject = string(pack, "projectId", string(pack, "project_id", ""));
            if (packSource.isEmpty() || packProject.isBlank()) {
                fail(response, 422, "InvalidRequestException", "a source (modrinth or curseforge) and a project"
                        + " are needed");
                return;
            }
            try {
                String file = string(pack, "fileId", string(pack, "file_id", ""));
                packPlan = reuse(plannedPacks.get(cacheKey("", packSource.orElseThrow(), packProject, file)));
                if (packPlan == null) {
                    packPlan = modpacks.plan(packSource.orElseThrow(), packProject, file);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(response, 503, "ServiceUnavailableException", "the request was interrupted");
                return;
            } catch (IOException e) {
                fail(response, 502, "BadGatewayHttpException", "the pack could not be read: " + e.getMessage());
                return;
            }
            if (packPlan.needsConfirmation() && !packConfirmed) {
                fail(response, 409, "ConflictHttpException", "This pack has no server build: " + packPlan.note()
                        + ". Continuing may leave a server that will not start until those mods are removed."
                        + " Send the same request with \"confirmed\": true to install it anyway.");
                return;
            }
            if (packPlan.loader().isEmpty() && !"curseforge-files".equals(packPlan.format())) {
                fail(response, 422, "InvalidRequestException", "this pack does not say which loader it needs");
                return;
            }
        }
        String provider = packPlan == null ? string(body, "provider", "paper") : packPlan.loader();
        String version = packPlan == null ? string(body, "version", "") : packPlan.minecraft();
        String build = packPlan == null ? string(body, "build", "") : packPlan.loaderVersion();
        String cleanProvider = provider.trim().toLowerCase(java.util.Locale.ROOT);
        boolean bundled = packPlan != null && "curseforge-files".equals(packPlan.format());
        if (!bundled && !SoftwareCatalog.knows(cleanProvider)) {
            fail(response, 422, "ValidationException", "Unknown server software <" + provider + ">.");
            return;
        }
        if (!bundled && "neoforge".equals(cleanProvider) && version.isBlank()) {
            fail(response, 422, "ValidationException", "Choose a Minecraft version for NeoForge.");
            return;
        }
        boolean isProxy = isProxyProvider(cleanProvider);
        int port = config.primaryPort();
        if (isProxy) {
            if (core.instances().stream().anyMatch(instance -> instance.role() == Instance.Role.PROXY)) {
                fail(response, 409, "ConflictHttpException",
                        "This network already has a proxy; a second one would fight it for the public port.");
                return;
            }
            int publicPort = config.primaryPort();
            // The public port belongs to the proxy, so a server already sitting on it has to move first. Naming
            // that server and the screen that moves it turns a bare "port is already used" into something the
            // operator can act on.
            for (Instance holder : core.instances()) {
                boolean holds = holder.port() == publicPort
                        || holder.allocations().stream().anyMatch(allocation -> allocation.port() == publicPort);
                if (holds) {
                    fail(response, 409, "ConflictHttpException",
                            "A proxy has to listen on the public port " + publicPort + ", and server <"
                                    + holder.id() + "> uses it. Change that server's port in its Network screen,"
                                    + " then create the proxy.");
                    return;
                }
            }
        }
        try {
            if (!isProxy && body.has("port")) {
                port = requiredInteger(body, "port");
            }
            int cpus = body.has("cpus") ? requiredInteger(body, "cpus") : 1;
            if (cpus > MAX_CPUS) {
                throw new IllegalArgumentException("CPU cores must be between 1 and " + MAX_CPUS + ".");
            }
            Instance instance = (isProxy
                    ? Instance.proxy(id, port)
                    : Instance.server(id, port))
                    .withName(string(body, "name", id))
                    .withMemoryMb(body.has("memoryMb") ? requiredInteger(body, "memoryMb") : 2048)
                    .withDiskMb(body.has("diskMb") ? requiredInteger(body, "diskMb") : 0)
                    .withCpus(cpus);
            if (packPlan != null) {
                // A pack names the Minecraft version, and that is what decides the Java it needs: picking the
                // wrong one is a server that dies with a class-version error a minute after it starts.
                String java = net.hydra.core.Adoption.javaForMinecraft(packPlan.minecraft());
                if (!java.isEmpty()) {
                    instance = instance.withJavaVersion(java);
                }
            }
            if (packPlan == null && !"custom".equals(cleanProvider) && !version.isBlank()) {
                // Preserve the target so Reinstall can retry even when the first download failed.
                instance = instance.withSoftware(cleanProvider, version.trim());
            }
            synchronized (core) {
                if (!isProxy && !body.has("port")) {
                    instance = instance.withPort(nextFreePort());
                }
                core.create(instance);
            }
            if (!"custom".equals(cleanProvider)) {
                installing.put(id, "queued");
            }
            activity.record("server:create", "Created the server \"" + instance.name() + "\"", actorOf(who, request),
                    id, Map.of("software", provider, "version", version));
            JsonObject created = serverObject(instance, request);
            if (packPlan != null) {
                prunePlans(plannedPacks, Planned::atMillis, System.currentTimeMillis());
                plannedPacks.put(cacheKey(id, packPlan.source(), packPlan.projectId(), packPlan.versionId()),
                        new Planned(packPlan, System.currentTimeMillis()));
                installModpackInBackground(instance, packPlan, true, packConfirmed, who, request);
            } else if ("custom".equals(cleanProvider)) {
                appendToConsole(id, "This server has no core yet. Upload your jar in Files, then name it in"
                        + " Startup -> JAR file, and start the server.");
            } else {
                installInBackground(id, cleanProvider, version, build, who, request);
            }
            json(response, 201, created);
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        } catch (IllegalArgumentException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
        }
    }

    /**
     * Writes a line into a server's console, creating the runtime if this is the first thing to
     * happen to the server. An install that fails before anything else must still leave a trace the
     * operator can read.
     */
    private void appendToConsole(String id, String line) {
        try {
            // Coloured by what it is, the same way the core's own console is: a notice of ours is grey, a failure
            // red, something finished green. A line that arrives with colour of its own keeps it.
            core.runtimeFor(id).console().append(net.hydra.core.Ansi.coloured(line));
        } catch (net.hydra.core.CoreException e) {
            // The server is gone; there is no console to write to and nothing to report it in.
        }
    }

    private static boolean isProxyProvider(String provider) {
        return "velocity".equals(provider) || "bungeecord".equals(provider);
    }

    /** Auto-assignment and Network share the same reservations. Wrap at the last TCP port. */
    private int nextFreePort() throws CoreException {
        Set<Integer> taken = reservedPorts();
        int first = Math.max(1024, config.primaryPort() + 1);
        for (int candidate = first; candidate <= 65535; candidate++) {
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        for (int candidate = 1024; candidate < first; candidate++) {
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        throw new CoreException(CoreException.Kind.CONFLICT, "No free server port is available.");
    }

    // ------------------------------------------------------------------ modpacks

    /** A pack in a list of results, in the panel's own shape. */
    private static JsonObject modpackEntry(Modpacks.Entry entry) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("id", entry.projectId());
        attributes.addProperty("slug", entry.slug());
        attributes.addProperty("title", entry.title());
        attributes.addProperty("description", entry.description());
        attributes.addProperty("author", entry.author());
        attributes.addProperty("icon", entry.iconUrl());
        attributes.addProperty("downloads", entry.downloads());
        attributes.addProperty("source", entry.source().name().toLowerCase(java.util.Locale.ROOT));
        JsonObject object = new JsonObject();
        object.addProperty("object", "modpack");
        object.add("attributes", attributes);
        return object;
    }

    private static JsonObject modpackPlan(Modpacks.Plan plan) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("source", plan.source().name().toLowerCase(java.util.Locale.ROOT));
        attributes.addProperty("project_id", plan.projectId());
        attributes.addProperty("project_name", plan.projectName());
        attributes.addProperty("version_id", plan.versionId());
        attributes.addProperty("version_name", plan.versionName());
        attributes.addProperty("minecraft", plan.minecraft());
        attributes.addProperty("loader", plan.loader());
        attributes.addProperty("loader_version", plan.loaderVersion());
        attributes.addProperty("format", plan.format());
        attributes.addProperty("mods", plan.mods());
        attributes.addProperty("client_only", plan.clientOnly());
        attributes.addProperty("optional", plan.optional());
        attributes.addProperty("server_side", plan.serverSide());
        attributes.addProperty("needs_confirmation", plan.needsConfirmation());
        attributes.addProperty("note", plan.note());
        attributes.addProperty("archive_bytes", plan.archiveSize());
        JsonObject object = new JsonObject();
        object.addProperty("object", "modpack_plan");
        object.add("attributes", attributes);
        return object;
    }

    private void modpackPreview(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can install a modpack.");
            return;
        }
        JsonObject body;
        try {
            body = body(request);
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        Optional<Modpacks.Source> source = Modpacks.Source.of(string(body, "source", ""));
        String projectId = string(body, "projectId", string(body, "project_id", ""));
        if (source.isEmpty() || projectId.isBlank()) {
            fail(response, 422, "InvalidRequestException", "a source (modrinth or curseforge) and a project are"
                    + " needed");
            return;
        }
        try {
            String fileId = string(body, "fileId", string(body, "file_id", ""));
            Modpacks.Plan plan = modpacks.plan(source.orElseThrow(), projectId, fileId);
            prunePlans(plannedPacks, Planned::atMillis, System.currentTimeMillis());
            // CurseForge may substitute a server archive with a different id than the selected file.
            plannedPacks.put(cacheKey("", plan.source(), projectId, fileId),
                    new Planned(plan, System.currentTimeMillis()));
            json(response, 200, modpackPlan(plan));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(response, 503, "ServiceUnavailableException", "the request was interrupted");
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException", "the pack could not be read: " + e.getMessage());
        }
    }

    /** A plan that has been read, and when: a pack that has been re-released since is read again. */
    private record Planned(Modpacks.Plan plan, long atMillis) {
    }

    /** How long a modpack plan nobody installed is worth keeping. */
    private static final java.time.Duration PLAN_LIFETIME = java.time.Duration.ofMinutes(30);

    /** How many of them are kept even when they are all recent. */
    private static final int PLAN_LIMIT = 64;

    /**
     * Forgets the modpack plans that were read and never installed.
     *
     * <p>A plan is kept only for the click between previewing a pack and installing it. A plan that was previewed
     * and abandoned would otherwise stay in memory for the life of the process, and the map would grow with every
     * preview an operator ever did.
     */
    static <T> void prunePlans(java.util.Map<String, T> plans, java.util.function.ToLongFunction<T> readAt,
                                   long now) {
        long oldest = now - PLAN_LIFETIME.toMillis();
        plans.entrySet().removeIf(entry -> readAt.applyAsLong(entry.getValue()) < oldest);
        if (plans.size() > PLAN_LIMIT) {
            // Still too many: the ones read longest ago go first.
            plans.entrySet().stream()
                    .sorted(java.util.Comparator.comparingLong(entry -> readAt.applyAsLong(entry.getValue())))
                    .limit(plans.size() - PLAN_LIMIT)
                    .map(java.util.Map.Entry::getKey)
                    .toList()
                    .forEach(plans::remove);
        }
    }

    private void modpackSearch(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can install a modpack.");
            return;
        }
        Optional<Modpacks.Source> source = Modpacks.Source.of(parameter(request, "source", "modrinth"));
        if (source.isEmpty()) {
            fail(response, 422, "InvalidRequestException", "source must be modrinth or curseforge");
            return;
        }
        try {
            JsonArray data = new JsonArray();
            for (Modpacks.Entry entry : modpacks.search(source.orElseThrow(), parameter(request, "q", ""),
                    intParameter(request, "limit", 20))) {
                data.add(modpackEntry(entry));
            }
            JsonObject answer = new JsonObject();
            answer.addProperty("object", "list");
            answer.add("data", data);
            json(response, 200, answer);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(response, 503, "ServiceUnavailableException", "the search was interrupted");
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException",
                    "the catalogue could not be reached: " + e.getMessage());
        }
    }

    private void modpackReleases(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who,
                                 String path) throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can install a modpack.");
            return;
        }
        String rest = path.substring("/api/client/modpacks/".length(), path.length() - "/versions".length());
        String[] pieces = rest.split("/");
        if (pieces.length < 2) {
            fail(response, 422, "InvalidRequestException", "a source and a project are needed");
            return;
        }
        Optional<Modpacks.Source> source = Modpacks.Source.of(pieces[0]);
        if (source.isEmpty()) {
            fail(response, 422, "InvalidRequestException", "source must be modrinth or curseforge");
            return;
        }
        try {
            JsonArray data = new JsonArray();
            for (Modpacks.Release release : modpacks.releases(source.orElseThrow(), pieces[1],
                    intParameter(request, "limit", 25))) {
                JsonObject attributes = new JsonObject();
                attributes.addProperty("id", release.versionId());
                attributes.addProperty("name", release.name());
                attributes.addProperty("minecraft", release.minecraft());
                attributes.addProperty("loader", release.loader());
                attributes.addProperty("bytes", release.size());
                JsonObject item = new JsonObject();
                item.addProperty("object", "modpack_version");
                item.add("attributes", attributes);
                data.add(item);
            }
            JsonObject answer = new JsonObject();
            answer.addProperty("object", "list");
            answer.add("data", data);
            json(response, 200, answer);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(response, 503, "ServiceUnavailableException", "the request was interrupted");
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException", "the catalogue could not be reached: " + e.getMessage());
        }
    }

    /**
     * Replaces this core with another jar while it runs.
     *
     * <p>The answer is written before the handover starts: the panel's listener is what a handover gives up, so
     * a client that waited for the completion of its own request would wait for a port that is gone. The work
     * runs on its own thread, and its progress goes to the host's console.
     */
    private void systemUpdate(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can replace the core.");
            return;
        }
        CoreUpdater updater = coreUpdater;
        if (updater == null) {
            fail(response, 503, "ServiceUnavailableException", "This core cannot replace itself: it was started"
                    + " with a launcher that does not support it.");
            return;
        }
        JsonObject body;
        try {
            body = body(request);
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        String file = string(body, "file", "server.jar");
        if (!body.has("confirmed") || !body.get("confirmed").getAsBoolean()) {
            fail(response, 409, "ConflictHttpException", "Replacing the running core is confirmed by hand: send"
                    + " \"confirmed\": true. No Minecraft server is stopped by it, and the panel comes back on"
                    + " the same port a few seconds later.");
            return;
        }
        // Checked before the answer: the client has to learn about a jar that does not work while the panel is
        // still there to say so. The handover itself then runs on its own thread, because it is the panel that
        // goes away with it.
        CoreUpdater validated = updater;
        try {
            Refusal refusal = validated.refuse(file);
            if (refusal != null) {
                fail(response, refusal.status(), refusal.type(), refusal.detail());
                return;
            }
        } catch (RuntimeException e) {
            fail(response, 500, "ServerErrorException", "the jar could not be checked: " + e.getMessage());
            return;
        }
        activity.record("system:core.update", "Started a core update from " + file, actorOf(who, request), null,
                Map.of("file", file));
        JsonObject answer = new JsonObject();
        answer.addProperty("object", "core_update");
        answer.addProperty("file", file);
        answer.addProperty("status", "the new core is being started; this panel answers this request and then"
                + " hands the port over for a few seconds");
        json(response, 202, answer);
        Thread worker = new Thread(() -> {
            net.hydra.core.HotUpdate.Outcome outcome = null;
            try {
                outcome = updater.update(file, line -> System.out.println("[hydra] " + line));
            } catch (RuntimeException e) {
                System.out.println("[hydra] the core update failed: " + e);
            }
            System.out.println("[hydra] core update " + (outcome != null && outcome.success() ? "succeeded: " : "failed: ")
                    + (outcome == null ? "see above" : outcome.message()));
        }, "hydra-core-update");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * `GET /api/client/system/updates` reports what the published releases say, and `POST` updates this core to
     * the newest of them: the jar is downloaded from the release, verified against the digest GitHub publishes
     * for that asset, and then handed over to the same in-place update a jar uploaded by hand goes through.
     *
     * <p>None of it is required for the panel to work. A core that cannot reach GitHub answers with the reason
     * and everything else in the panel is unaffected.
     */
    private void systemUpdates(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can update the core.");
            return;
        }
        net.hydra.core.Updates check = updates;
        if (check == null) {
            fail(response, 503, "ServiceUnavailableException", "This core does not know where it is published, so"
                    + " it cannot check for newer versions.");
            return;
        }
        if ("POST".equals(request.getMethod())) {
            updateFromGithub(request, response, who, check);
            return;
        }
        if (!"GET".equals(request.getMethod())) {
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
            return;
        }
        // Ten minutes: an operator who reloads, or a script that polls, is answered from memory rather than by
        // asking GitHub again.
        check.checkIfStale(java.time.Duration.ofMinutes(10));
        JsonObject answer = new JsonObject();
        answer.addProperty("object", "core_updates");
        answer.addProperty("repository", check.repository());
        answer.addProperty("current", check.current());
        answer.addProperty("checked_at", check.checkedAt());
        if (check.error() != null) {
            answer.addProperty("error", check.error());
        }
        check.latest().ifPresent(release -> {
            answer.add("latest", releaseObject(release));
            answer.addProperty("update_available", check.newer(release));
        });
        // Read from the file rather than remembered: the console of a running core can turn it on, and the answer
        // has to be about what the next start will read.
        answer.addProperty("auto_update", net.hydra.core.CoreConfig.autoUpdateIn(
                core.root().resolve(net.hydra.core.CoreConfig.CONFIG_FILE_NAME), System.getenv()));
        json(response, 200, answer);
    }

    /** The half of the update check that downloads a release and hands the core over to it. */
    private void updateFromGithub(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who,
                                  net.hydra.core.Updates check) throws IOException {
        CoreUpdater updater = coreUpdater;
        if (updater == null) {
            fail(response, 503, "ServiceUnavailableException", "This core cannot replace itself: it was started"
                    + " with a launcher that does not support it.");
            return;
        }
        JsonObject body;
        try {
            body = body(request);
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        if (!body.has("confirmed") || !body.get("confirmed").getAsBoolean()) {
            fail(response, 409, "ConflictHttpException", "Updating the core from GitHub is confirmed by hand: send"
                    + " \"confirmed\": true. No Minecraft server is stopped by it, and the panel comes back on the"
                    + " same port a few seconds later.");
            return;
        }
        check.checkIfStale(java.time.Duration.ofMinutes(10));
        net.hydra.core.Updates.Release release = check.available().orElse(null);
        if (release == null) {
            fail(response, 409, "ConflictHttpException", check.error() != null
                    ? "the update check could not answer: " + check.error()
                    : "version " + check.current() + " is already the newest release");
            return;
        }
        java.nio.file.Path file;
        try {
            file = check.download(release);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(response, 503, "ServiceUnavailableException", "the request was interrupted");
            return;
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException", "the release could not be downloaded: " + e.getMessage());
            return;
        }
        String name = file.getFileName().toString();
        try {
            Refusal refusal = updater.refuse(name);
            if (refusal != null) {
                fail(response, refusal.status(), refusal.type(), refusal.detail());
                return;
            }
        } catch (RuntimeException e) {
            fail(response, 500, "ServerErrorException", "the jar could not be checked: " + e.getMessage());
            return;
        }
        activity.record("system:core.update", "Started a core update to " + release.tag() + " from GitHub",
                actorOf(who, request), null, Map.of("version", release.version(), "asset", name));
        JsonObject answer = new JsonObject();
        answer.addProperty("object", "core_update");
        answer.addProperty("file", name);
        answer.addProperty("version", release.version());
        answer.addProperty("status", "the new core is being started; this panel answers this request and then"
                + " hands the port over for a few seconds");
        json(response, 202, answer);
        Thread worker = new Thread(() -> {
            net.hydra.core.HotUpdate.Outcome outcome = null;
            try {
                outcome = updater.update(name, line -> System.out.println("[hydra] " + line));
            } catch (RuntimeException e) {
                System.out.println("[hydra] the core update failed: " + e);
            }
            System.out.println("[hydra] core update to " + release.tag() + " "
                    + (outcome != null && outcome.success() ? "succeeded: " : "failed: ")
                    + (outcome == null ? "see above" : outcome.message()));
            if (outcome != null && outcome.success()) {
                // The container starts the same file name on every restart, so the new core is left where this one
                // was started from: an update that only lives until the next restart is not an update.
                java.nio.file.Path inPlace = net.hydra.core.HotUpdate.installAsLaunchableJar(
                        core.root().resolve(name), core.root());
                System.out.println("[hydra] the new core is at " + inPlace.getFileName()
                        + (inPlace.getFileName().toString().equals(name)
                                ? " (a container restart still starts the old one)"
                                : " and a restart of the container starts it too"));
            }
        }, "hydra-core-update");
        worker.setDaemon(true);
        worker.start();
    }

    /** One release, in the shape the interface and a script can both read. */
    private static JsonObject releaseObject(net.hydra.core.Updates.Release release) {
        JsonObject object = new JsonObject();
        object.addProperty("tag", release.tag());
        object.addProperty("version", release.version());
        object.addProperty("name", release.name());
        object.addProperty("html_url", release.htmlUrl());
        object.addProperty("published_at", release.publishedAt());
        object.addProperty("notes", release.notes());
        net.hydra.core.Updates.Asset asset = release.asset();
        if (asset != null) {
            JsonObject jar = new JsonObject();
            jar.addProperty("name", asset.name());
            jar.addProperty("url", asset.url());
            jar.addProperty("size", asset.size());
            jar.addProperty("sha256", asset.sha256());
            jar.addProperty("verifiable", asset.verifiable());
            object.add("jar", jar);
        }
        return object;
    }

    /** `/api/client/servers/{id}/modpack/plan` and `/install`. */
    private void modpackApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                            PanelTokens.Session who, String[] parts) throws IOException {
        if (!require(who, instance.id(), Permission.STARTUP, response)) {
            return;
        }
        String action = parts.length > 2 ? parts[2] : "";
        JsonObject body;
        try {
            body = body(request);
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
            return;
        }
        Optional<Modpacks.Source> source = Modpacks.Source.of(string(body, "source", ""));
        String projectId = string(body, "projectId", string(body, "project_id", ""));
        String fileId = string(body, "fileId", string(body, "file_id", ""));
        if (source.isEmpty() || projectId.isBlank()) {
            fail(response, 422, "InvalidRequestException", "a source (modrinth or curseforge) and a project are"
                    + " needed");
            return;
        }
        String key = cacheKey(instance.id(), source.orElseThrow(), projectId, fileId);
        try {
            Modpacks.Plan plan = reuse(plannedPacks.get(key));
            if (plan == null) {
                plan = modpacks.plan(source.orElseThrow(), projectId, fileId);
                prunePlans(plannedPacks, Planned::atMillis, System.currentTimeMillis());
                plannedPacks.put(key, new Planned(plan, System.currentTimeMillis()));
            }
            if ("plan".equals(action)) {
                json(response, 200, modpackPlan(plan));
                return;
            }
            if (!"install".equals(action)) {
                fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                return;
            }
            boolean confirmed = body.has("confirmed") && body.get("confirmed").getAsBoolean();
            if (plan.needsConfirmation() && !confirmed) {
                // The one thing that must not happen silently: a client pack installed without the operator
                // being told that some of its mods will refuse to run on a server.
                fail(response, 409, "ConflictHttpException", "This pack has no server build: " + plan.note()
                        + ". Continuing may leave a server that will not start until those mods are removed."
                        + " Send the same request with \"confirmed\": true to install it anyway.");
                return;
            }
            if (installs.isShutdown()) {
                fail(response, 503, "ServiceUnavailableException", "The panel is shutting down.");
                return;
            }
            installModpackInBackground(instance, plan, false, confirmed, who, request);
            JsonObject answer = new JsonObject();
            answer.addProperty("object", "modpack_install");
            answer.addProperty("status", "installing " + plan.projectName() + " " + plan.versionName());
            json(response, 202, answer);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(response, 503, "ServiceUnavailableException", "the request was interrupted");
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException", "the pack could not be read: " + e.getMessage());
        }
    }

    private static String cacheKey(String serverId, Modpacks.Source source, String projectId, String fileId) {
        return serverId + "|" + source + "|" + projectId + "|" + fileId;
    }

    /** A plan read less than half an hour ago, reused so a preview is not paid for twice. */
    private static Modpacks.Plan reuse(Planned planned) {
        if (planned == null || System.currentTimeMillis() - planned.atMillis() > PLAN_LIFETIME.toMillis()) {
            return null;
        }
        Modpacks.Plan plan = planned.plan();
        return plan.archive() == null || java.nio.file.Files.isRegularFile(plan.archive()) ? plan : null;
    }

    /** The loader, then the pack's own files: long, so it runs where the other installs run. */
    private void installModpackInBackground(Instance instance, Modpacks.Plan plan, boolean freshServer, boolean confirmed,
                                            PanelTokens.Session who, HttpServletRequest request) {
        String id = instance.id();
        installing.put(id, "modpack " + plan.projectName());
        ActivityLog.Actor actor = actorOf(who, request);
        try {
            installs.submit(() -> {
                try {
                    java.util.function.Consumer<String> progress = line -> {
                        installing.put(id, line);
                        appendToConsole(id, line);
                    };
                    modpacks.install(core, instance, plan, (provider, minecraft, loaderVersion) -> {
                        Software resolved = software.resolve(provider, minecraft, loaderVersion);
                        progress.accept("Installing " + resolved.describe());
                        core.install(id, resolved, progress);
                    }, freshServer, confirmed, progress);
                    activity.record("server:modpack.install",
                            "Installed the modpack " + plan.projectName() + " " + plan.versionName(), actor, id,
                            Map.of("source", plan.source().name(), "project", plan.projectId(),
                                    "version", plan.versionId(), "loader", plan.loader(),
                                    "minecraft", plan.minecraft(),
                                    "server_side", String.valueOf(plan.serverSide())));
                    plannedPacks.remove(cacheKey(id, plan.source(), plan.projectId(), plan.versionId()));
                } catch (Exception e) {
                    String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    // The stack goes to the host's console: "modpack install failed" with no line to look at is
                    // the kind of message an operator can do nothing with.
                    e.printStackTrace(System.out);
                    installing.put(id, "modpack failed: " + reason);
                    appendToConsole(id, "modpack install failed: " + reason);
                    activity.record("server:modpack.failed", "The modpack install failed: " + reason, actor, id,
                            Map.of("source", plan.source().name(), "project", plan.projectId()));
                } finally {
                    installing.remove(id);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            installing.remove(id);
            appendToConsole(id, "the modpack install could not start: the panel is shutting down");
        }
    }

    /**
     * Fetches the vanilla server jar that a Paper-family launcher downloads for itself on its first start.
     *
     * <p>That launcher cannot run anything until it has the vanilla server jar, and it fetches it by itself the
     * first time a server starts - from Mojang's CDN, into {@code cache/mojang_<version>.jar}. A container that
     * cannot reach that CDN hangs at that step with no traffic and no error: the console shows
     * {@code Downloading mojang_<version>.jar} for ever and the server never starts.
     *
     * <p>Fetching it here, during the install, where a download and its failure are expected and reported, makes
     * the first start local and turns an unreachable CDN into an install that says so.
     *
     * @return the file left in the launcher's own cache directory
     */
    private java.nio.file.Path fetchVanillaJarForPaper(String instanceId, String minecraftVersion,
                                                       java.util.function.Consumer<String> progress) {
        java.nio.file.Path cache = core.instanceDirectory(instanceId).resolve("cache");
        try {
            Software vanilla = software.resolve("vanilla", minecraftVersion, "");
            java.nio.file.Files.createDirectories(cache);
            String name = "mojang_" + minecraftVersion + ".jar";
            java.nio.file.Path target = cache.resolve(name);
            if (java.nio.file.Files.isRegularFile(target) && vanilla.checksum() != null
                    && !vanilla.checksum().isBlank()
                    && Downloader.digest(target, "SHA-1").equalsIgnoreCase(vanilla.checksum())) {
                progress.accept("  " + name + " is already in place, so the first start needs nothing from Mojang");
                return target;
            }
            long megabytes = vanilla.size() > 0 ? vanilla.size() / (1024 * 1024) : 0L;
            progress.accept("Paper needs the vanilla server jar for its first start"
                    + (megabytes > 0 ? " (" + megabytes + " MB)" : "") + "; fetching it now, so that the first start"
                    + " does not have to reach Mojang");
            Software named = new Software(vanilla.provider(), vanilla.providerName(), vanilla.version(),
                    vanilla.buildId(), name, vanilla.url(), vanilla.checksum() == null ? "" : vanilla.checksum(),
                    vanilla.checksumAlgorithm(), vanilla.size(), vanilla.minimumJava(), java.util.List.of(), false);
            return new Downloader("hydra-core").download(named, cache);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException e) {
            // Best effort on purpose: the launcher fetches this for itself, so a version manifest that answered
            // slowly must not turn a working install into a failed one. What an operator has to know is said here,
            // and said again when they start the server with the jar still missing.
            progress.accept("  the vanilla server jar could not be fetched now: " + e.getMessage());
            progress.accept("  the first start will fetch it itself, and will hang without an answer from Mojang;"
                    + " this container has to be able to reach piston-data.mojang.com");
            return null;
        }
    }

    /**
     * Says, before a Paper server starts, when the vanilla jar it fetches on its first start is not there.
     *
     * <p>That download is the one step of a first start that needs Mojang, and a container that cannot reach it
     * shows no traffic and no error while the server never comes up. Saying it here is the difference between that
     * and a line an operator can act on.
     */
    private void warnWhenPaperStillNeedsItsVanillaJar(Instance instance) {
        if (!"paper".equals(instance.software())) {
            return;
        }
        java.nio.file.Path cached = core.instanceDirectory(instance)
                .resolve("cache").resolve("mojang_" + instance.softwareVersion() + ".jar");
        if (!java.nio.file.Files.isRegularFile(cached)) {
            appendToConsole(instance.id(), "[hydra] this Paper server has no vanilla server jar in cache/"
                    + "mojang_" + instance.softwareVersion() + ".jar: the first start will fetch it from Mojang"
                    + " (about 60 MB) and will hang if this container cannot reach it");
        }
    }

    private void installInBackground(String id, String provider, String version, String build,
                                     PanelTokens.Session who, HttpServletRequest request) {
        installing.put(id, "resolving " + provider);
        // The actor is read here, on the request thread: a servlet request object is recycled the
        // moment the response is written, and a background thread holding one is holding nothing.
        ActivityLog.Actor actor = actorOf(who, request);
        try {
            installs.submit(() -> {
            try {
                Software resolved = software.resolve(provider, version, build);
                installing.put(id, "downloading " + resolved.describe());
                core.install(id, resolved, line -> {
                    installing.put(id, line);
                    appendToConsole(id, line);
                });
                if ("paper".equals(resolved.provider())) {
                    // The Paper launcher fetches this for itself on the first start; doing it here is the
                    // difference between a reported install failure and a server that hangs for ever.
                    fetchVanillaJarForPaper(id, resolved.version(), line -> {
                        installing.put(id, line);
                        appendToConsole(id, line);
                    });
                }
                activity.record("server:install", "Installed " + resolved.describe(), actor, id,
                        Map.of("provider", provider, "version", resolved.version(), "build", resolved.buildId()));
            } catch (Exception e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                installing.put(id, "failed: " + reason);
                appendToConsole(id, "install failed: " + reason);
                activity.record("server:install.failed", "The install failed: " + reason, actor, id,
                        Map.of("provider", provider));
            } finally {
                // The message stays for the operator to read but no longer counts as in progress.
                installing.remove(id);
            }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Only reachable in the instant between the check above and this line.
            installing.remove(id);
            appendToConsole(id, "install could not start: the panel is shutting down");
        }
    }

    /**
     * Fetches a JVM the operator has just chosen, in the background.
     *
     * <p>Fifty megabytes do not belong in the request that saves a setting: it would answer a browser that
     * had given up, and the operator would read a failure for something that works. The console says which
     * way it went, so choosing a Java version and then not finding it is never a mystery. An install fetches
     * the JVM it needs on the way, so this only fires when the version was changed by hand.
     */
    private void fetchJavaInBackground(String id, String majorVersion) {
        if (core.existingJavaFor(majorVersion).isPresent()) {
            return;
        }
        try {
            installs.submit(() -> {
                appendToConsole(id, "Java " + majorVersion + " is not on this host; fetching it now");
                try {
                    Path java = core.javaFor(majorVersion);
                    appendToConsole(id, "Java " + majorVersion + " is ready: " + java);
                } catch (net.hydra.core.CoreException e) {
                    appendToConsole(id, "Java " + majorVersion + " could not be fetched: " + e.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            appendToConsole(id, "Java " + majorVersion + " could not be fetched: the panel is shutting down");
        }
    }

    /** One server's screens: details, live stats, power, console commands, rename and the socket. */
    private void serversApi(HttpServletRequest request, HttpServletResponse response, String path,
                            PanelTokens.Session who) throws IOException {
        String rest = path.substring("/api/client/servers/".length());
        String[] parts = rest.split("/");
        String id = java.net.URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
        Instance instance = core.instances().stream().filter(i -> i.id().equals(id)).findFirst().orElse(null);
        if (instance == null) {
            fail(response, 404, "NotFoundHttpException", "The requested server was not found.");
            return;
        }
        if (!authorizer.canSee(who, id)) {
            fail(response, 403, "AccessDeniedHttpException",
                    "You do not have permission to access this server.");
            return;
        }
        String section = parts.length > 1 ? parts[1] : "";
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());

        switch (section) {
            case "" -> {
                if ("DELETE".equals(request.getMethod())) {
                    deleteServer(response, instance, who, request);
                    return;
                }
                if (!read) {
                    fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                    return;
                }
                json(response, 200, serverDetail(instance, who, request));
            }
            case "resources" -> {
                require(who, id, Permission.CONSOLE_READ, response);
                if (response.isCommitted()) {
                    return;
                }
                json(response, 200, resources(instance));
            }
            case "power" -> {
                if (!require(who, id, Permission.POWER, response)) {
                    return;
                }
                power(response, instance, readBody(request), who, request);
            }
            case "command" -> {
                if (!require(who, id, Permission.CONSOLE_WRITE, response)) {
                    return;
                }
                command(response, instance, readBody(request), who, request);
            }
            case "websocket" -> {
                if (!require(who, id, Permission.CONSOLE_READ, response)) {
                    return;
                }
                json(response, 200, websocketToken(instance, who, request));
            }
            case "players" -> {
                if (!require(who, instance.id(), Permission.CONSOLE_READ, response)) {
                    return;
                }
                try {
                    JsonArray names = new JsonArray();
                    core.players(instance.id()).forEach(names::add);
                    JsonObject answer = new JsonObject();
                    answer.addProperty("object", "list");
                    answer.add("data", names);
                    json(response, 200, answer);
                } catch (CoreException e) {
                    fail(response, e);
                }
            }
            case "logs" -> {
                if (!require(who, id, Permission.CONSOLE_READ, response)) {
                    return;
                }
                int size = Math.min(Math.max(intParameter(request, "size", 100), 1), 1000);
                List<String> lines = core.runtime(instance.id())
                        .map(runtime -> runtime.console().tail(size))
                        .orElse(List.of());
                JsonObject answer = new JsonObject();
                // Plain text: this answer is read, copied and saved, unlike the console websocket, which is a
                // terminal and renders the colours the server writes.
                answer.addProperty("data", String.join(System.lineSeparator(),
                        lines.stream().map(net.hydra.core.Ansi::strip).toList()));
                json(response, 200, answer);
            }
            case "settings" -> {
                String action = parts.length > 2 ? parts[2] : "";
                if ("reinstall".equals(action)) {
                    reinstall(response, instance, who, request);
                    return;
                }
                if (!"rename".equals(action)) {
                    fail(response, 501, "NotImplementedException",
                            "this server setting is not wired to the core yet: " + path);
                    return;
                }
                if (!require(who, id, Permission.STARTUP, response)) {
                    return;
                }
                rename(response, instance, readBody(request), who, request);
            }
            case "files" -> filesApi(request, response, instance, who, parts.length > 2 ? parts[2] : "");
            case "marketplace" -> marketplaceApi(request, response, instance, who,
                    parts.length > 2 ? parts[2] : "", java.net.URI.create(request.getRequestURI()
                            + (request.getQueryString() == null ? "" : "?" + request.getQueryString())));
            case "users" -> subusersApi(request, response, instance, who, parts);
            case "startup" -> startupApi(request, response, instance, who, parts, request.getRequestURI());
            case "modpack" -> modpackApi(request, response, instance, who, parts);
            case "activity" -> {
                if (!require(who, id, Permission.ACTIVITY, response)) {
                    return;
                }
                json(response, 200, activityPage(request, entries -> activity.forServer(instance.id(), entries)));
            }
            case "backups" -> backupsApi(request, response, instance, who, parts);
            case "databases" -> databasesApi(request, response, instance, who, parts);
            case "network" -> networkApi(request, response, instance, who, parts);
            case "schedules" -> schedulesApi(request, response, instance, who, parts);
            default -> fail(response, 501, "NotImplementedException",
                    "this part of the interface is not wired to the core yet: " + path);
        }
    }

    /**
     * The startup screen. The interface renders whatever variables we describe, so ours are the four
     * things that actually decide how this core runs a server - and the startup line it shows is the
     * command line those values produce.
     */
    private void startupApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                            PanelTokens.Session who, String[] parts, String path) throws IOException {
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
        if (!require(who, instance.id(), Permission.STARTUP, response)) {
            return;
        }
        String action = parts.length > 2 ? parts[2] : "";
        try {
            if (action.equals("variable")) {
                JsonObject body = body(request);
                String key = string(body, "key", "");
                String value = string(body, "value", "");
                Instance updated = applyVariable(instance, key, value);
                if (updated != instance) {
                    core.update(updated);
                    activity.record("server:startup.set", "Changed " + key + " to " + value,
                            actorOf(who, request), instance.id(), Map.of("key", key, "value", value));
                    if ("SERVER_JAVA".equals(key)) {
                        // The next start is where a missing JVM would otherwise be fetched, inside a request
                        // that has no way to wait for it; see fetchJavaInBackground.
                        fetchJavaInBackground(updated.id(), updated.javaVersion());
                    }
                }
                JsonObject variable = variableObject(keyOf(updated, key), updated);
                variable.add("meta", startupMeta(updated));
                json(response, 200, variable);
                return;
            }
            if (read) {
                JsonArray data = new JsonArray();
                for (String key : VARIABLE_KEYS) {
                    data.add(variableObject(key, instance));
                }
                JsonObject wrapper = new JsonObject();
                wrapper.addProperty("object", "list");
                wrapper.add("data", data);
                wrapper.add("meta", startupMeta(instance));
                json(response, 200, wrapper);
                return;
            }
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        }
    }

    private static final java.util.List<String> VARIABLE_KEYS =
            java.util.List.of("SERVER_JARFILE", "SERVER_JAVA", "SERVER_JVM_ARGS", "SERVER_APP_ARGS",
                    "SERVER_MEMORY", "SERVER_CPU_LIMIT", "SERVER_DISK_LIMIT", "AUTOSTART");

    private static String keyOf(Instance instance, String key) {
        return VARIABLE_KEYS.contains(key) ? key : VARIABLE_KEYS.get(0);
    }

    /** Applies one startup variable to an instance, refusing a value the instance cannot hold. */
    private static Instance applyVariable(Instance instance, String key, String value) throws IOException {
        try {
            return switch (key) {
                case "SERVER_JARFILE" -> value.equals(instance.jar()) ? instance
                        : instance.withJar(value).withLaunch(net.hydra.core.LaunchMode.JAR, "");
                case "SERVER_JAVA" -> {
                    // The version is checked where it is typed: substituting another one at start time would
                    // mean a server running on a Java nobody chose, and the panel saying otherwise.
                    if (!net.hydra.core.JavaRuntimes.isSupported(value)) {
                        throw new IOException(net.hydra.core.JavaRuntimes.refusal(value));
                    }
                    yield instance.withJavaVersion(value.trim());
                }
                case "SERVER_JVM_ARGS" -> instance.withJvmArgs(value);
                case "SERVER_APP_ARGS" -> instance.withAppArgs(value);
                case "SERVER_MEMORY" -> instance.withMemoryMb(number(key, value, 128, Integer.MAX_VALUE));
                case "SERVER_CPU_LIMIT" -> instance.withCpus(number(key, value, 1, MAX_CPUS));
                case "SERVER_DISK_LIMIT" -> instance.withDiskMb(number(key, value, 0, 2 * 1024 * 1024));
                case "AUTOSTART" -> instance.withAutostart(yesOrNo(key, value));
                default -> throw new IOException("there is no startup variable called <" + key + ">");
            };
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage());
        }
    }

    /** The most cores a server may be told it has; more than any container we run in. */
    private static final int MAX_CPUS = 256;

    /** A number the operator typed, or a refusal that names the variable. */
    private static int number(String key, String raw, int minimum, int maximum) throws IOException {
        int parsed;
        try {
            parsed = Integer.parseInt(raw == null ? "" : raw.trim());
        } catch (NumberFormatException e) {
            throw new IOException(key + " must be a whole number, not <" + raw + ">");
        }
        if (parsed < minimum || parsed > maximum) {
            throw new IOException(key + " must be between " + minimum + " and " + maximum + ", not " + parsed);
        }
        return parsed;
    }

    private JsonObject startupMeta(Instance instance) {
        JsonObject meta = new JsonObject();
        meta.addProperty("startup_command", invocationOf(instance));
        meta.addProperty("raw_startup_command", invocationOf(instance));
        return meta;
    }

    private JsonObject variableObject(String key, Instance instance) {
        String value = switch (key) {
            case "SERVER_JARFILE" -> instance.jar();
            case "SERVER_JAVA" -> instance.javaVersion();
            case "SERVER_JVM_ARGS" -> instance.jvmArgs();
            case "SERVER_APP_ARGS" -> instance.appArgs();
            case "SERVER_MEMORY" -> String.valueOf(instance.memoryMb());
            case "SERVER_CPU_LIMIT" -> String.valueOf(instance.cpus());
            case "SERVER_DISK_LIMIT" -> String.valueOf(instance.diskMb());
            default -> "";
        };
        JsonObject attributes = new JsonObject();
        attributes.addProperty("name", switch (key) {
            case "SERVER_JARFILE" -> "Server Jar File";
            case "AUTOSTART" -> "Start on boot";
            case "SERVER_JAVA" -> "Java Version";
            case "SERVER_JVM_ARGS" -> "JVM Arguments";
            case "SERVER_APP_ARGS" -> "Application Arguments";
            case "SERVER_MEMORY" -> "Memory (MB)";
            case "SERVER_CPU_LIMIT" -> "CPU Cores";
            case "SERVER_DISK_LIMIT" -> "Disk Limit (MB)";
            default -> key;
        });
        attributes.addProperty("description", switch (key) {
            case "SERVER_JARFILE" -> "The jar this server runs, as a file name inside its own directory."
                    + " Change it from the install screen when you switch software.";
            case "SERVER_JAVA" -> "Which Java the core must find for this server.";
            case "SERVER_JVM_ARGS" -> "Passed to the JVM, before the jar. The heap ceiling and the processor"
                    + " count are added by the core and are shown in the startup command above.";
            case "SERVER_APP_ARGS" -> "Passed to the server after the jar, for example nogui.";
            case "SERVER_MEMORY" -> "The heap this server may use, in megabytes. Starting it is refused when"
                    + " the running servers would not fit the container.";
            case "SERVER_CPU_LIMIT" -> "How many cores this server's JVM is told it has (-XX:ActiveProcessorCount).";
            case "AUTOSTART" -> "Whether this server starts by itself when the core starts (true or false)."
                    + " A server that was running while the core was updated or restarted comes back on its own.";
            case "SERVER_DISK_LIMIT" -> "How much this server's own folder may hold, in megabytes. 0 means no"
                    + " limit. Uploads, edits, archives and installs are refused when they would not fit.";
            default -> "";
        });
        attributes.addProperty("env_variable", key);
        attributes.addProperty("default_value", defaultFor(key));
        attributes.addProperty("server_value", value);
        attributes.addProperty("is_editable", true);
        attributes.addProperty("rules", "SERVER_JARFILE".equals(key) ? "required|string"
                : isNumeric(key) ? "required|numeric" : "nullable|string");
        JsonObject object = new JsonObject();
        object.addProperty("object", "server_variable");
        object.add("attributes", attributes);
        return object;
    }

    /** A startup variable that is a yes or a no, refused clearly when it is neither. */
    private static boolean yesOrNo(String key, String value) throws IOException {
        String clean = value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (clean) {
            case "true", "yes", "on", "1" -> true;
            case "false", "no", "off", "0", "" -> false;
            default -> throw new IOException("<" + value + "> is not a yes or a no for " + key);
        };
    }

    private static boolean isNumeric(String key) {
        return "SERVER_MEMORY".equals(key) || "SERVER_CPU_LIMIT".equals(key) || "SERVER_DISK_LIMIT".equals(key);
    }

    private static String defaultFor(String key) {
        return switch (key) {
            case "SERVER_JARFILE" -> "paper.jar";
            case "SERVER_JAVA" -> "21";
            case "SERVER_MEMORY" -> "2048";
            case "SERVER_CPU_LIMIT" -> "2";
            case "SERVER_DISK_LIMIT" -> "0";
            case "AUTOSTART" -> "false";
            default -> "";
        };
    }

    /** A page of the activity log, in the shape the interface's own transformer reads. */
    private JsonObject activityPage(HttpServletRequest request,
                                    java.util.function.IntFunction<List<ActivityLog.Entry>> source) {
        int page = intParameter(request, "page", 1);
        int perPage = Math.min(Math.max(intParameter(request, "per_page", 25), 1), 100);
        List<ActivityLog.Entry> entries = source.apply(200);
        int from = Math.min((page - 1) * perPage, entries.size());
        int to = Math.min(from + perPage, entries.size());

        JsonArray data = new JsonArray();
        for (ActivityLog.Entry entry : entries.subList(from, to)) {
            data.add(activityObject(entry));
        }
        JsonObject pagination = new JsonObject();
        pagination.addProperty("total", entries.size());
        pagination.addProperty("count", data.size());
        pagination.addProperty("per_page", perPage);
        pagination.addProperty("current_page", page);
        pagination.addProperty("total_pages", Math.max(1, (int) Math.ceil(entries.size() / (double) perPage)));
        JsonObject meta = new JsonObject();
        meta.add("pagination", pagination);

        JsonObject response = new JsonObject();
        response.addProperty("object", "list");
        response.add("data", data);
        response.add("meta", meta);
        return response;
    }

    private JsonObject activityObject(ActivityLog.Entry entry) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("id", entry.id());
        attributes.addProperty("batch", entry.batch());
        attributes.addProperty("event", entry.event());
        attributes.addProperty("description", entry.description());
        attributes.addProperty("ip", entry.ip());
        attributes.addProperty("is_api", entry.api());
        attributes.addProperty("has_additional_metadata", !entry.properties().isEmpty());
        attributes.addProperty("timestamp",
                java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.ofEpochMilli(
                        entry.timestampMillis())));
        JsonObject properties = new JsonObject();
        new java.util.TreeMap<>(entry.properties()).forEach(properties::addProperty);
        attributes.add("properties", properties);

        JsonObject actorAttributes = new JsonObject();
        actorAttributes.addProperty("uuid", entry.actorId());
        actorAttributes.addProperty("username", entry.actorUsername());
        actorAttributes.addProperty("email", entry.actorEmail());
        actorAttributes.addProperty("image", gravatar(entry.actorEmail()));
        actorAttributes.addProperty("root_admin", false);
        actorAttributes.addProperty("use_totp", false);
        actorAttributes.addProperty("language", "en");
        actorAttributes.addProperty("created_at", "");
        actorAttributes.addProperty("updated_at", "");
        JsonObject actor = new JsonObject();
        actor.addProperty("object", "user");
        actor.add("attributes", actorAttributes);
        JsonObject relationships = new JsonObject();
        relationships.add("actor", actor);
        attributes.add("relationships", relationships);

        JsonObject object = new JsonObject();
        object.addProperty("object", "activity_log");
        object.add("attributes", attributes);
        return object;
    }

    /**
     * The email field, or a line saying there is none. Email is off unless the operator turned it on,
     * because an address means a mail setup and every user having one - and the identifier here is
     * the username.
     */
    private String emailField() {
        if (config.email().isDisabled()) {
            return "<p class=\"lead\" style=\"margin-top:1rem\">This panel identifies accounts by"
                    + " username; no email address is needed.</p>";
        }
        return "<label for=\"email\">Email</label>\n"
                + "                        <input id=\"email\" name=\"email\" type=\"email\""
                + " autocomplete=\"email\" required>";
    }

    /**
     * The marketplace is a screen of the interface now - its own section in the server's navigation, served
     * from the bundle - so this address exists only to carry an old bookmark to it.
     */
    private void marketplacePage(HttpServletRequest request, HttpServletResponse response) {
        Optional<PanelTokens.Session> session = session(request);
        if (session.isEmpty()) {
            response.setStatus(302);
            response.setHeader("Location", "/auth/login");
            return;
        }
        String server = request.getParameter("server");
        if (server != null && !server.isBlank() && authorizer.canSee(session.orElseThrow(), server)) {
            response.setStatus(302);
            response.setHeader("Location", "/server/" + server + "/marketplace");
            return;
        }
        response.setStatus(302);
        response.setHeader("Location", "/");
    }

    /**
     * Everything the administration screen shows, in one answer.
     *
     * <p>The screen is part of the panel's own interface, so this is one round trip for it: what this core runs, what
     * it has handed out, and what has happened lately. Administrators only, because all of it is other people's.
     */
    private void adminOverview(HttpServletResponse response) throws IOException {
        JsonObject answer = new JsonObject();
        // The running version, so the screen that says what this node runs can also say where its source is.
        answer.addProperty("version", Launcher.VERSION);
        List<Instance> instances = core.instances();
        int live = (int) instances.stream()
                .filter(instance -> core.runtime(instance.id()).map(ServerRuntime::isAlive).orElse(false))
                .count();
        answer.addProperty("servers_running", live);
        answer.addProperty("servers_total", instances.size());

        JsonArray servers = new JsonArray();
        for (Instance instance : instances) {
            JsonObject row = new JsonObject();
            row.addProperty("id", instance.id());
            row.addProperty("name", instance.name());
            row.addProperty("state", core.runtime(instance.id())
                    .map(runtime -> runtime.state().name().toLowerCase(Locale.ROOT)).orElse("offline"));
            row.addProperty("memory_mb", instance.memoryMb());
            row.addProperty("cpus", instance.cpus());
            row.addProperty("disk_mb", instance.diskMb());
            row.addProperty("port", instance.port());
            row.addProperty("autostart", instance.autostart());
            row.addProperty("software", instance.software().isEmpty() ? ""
                    : instance.software() + " " + instance.softwareVersion());
            servers.add(row);
        }
        answer.add("servers", servers);

        List<Database> allocated = databases.all();
        answer.addProperty("databases_total", allocated.size());
        answer.addProperty("databases_configured", databasesConfigured());
        answer.addProperty("databases_per_server", config.database().limitPerServer());
        answer.addProperty("database_host", config.database().isConfigured()
                ? config.database().publicHostOr(config.publicAddress()) + ":" + config.database().publicPort()
                : "");
        JsonArray databases = new JsonArray();
        for (Database database : allocated) {
            JsonObject row = new JsonObject();
            row.addProperty("id", database.id());
            row.addProperty("name", database.name());
            row.addProperty("server", database.instanceId());
            row.addProperty("engine", database.engineId());
            row.addProperty("endpoint", database.host() + ":" + database.port());
            row.addProperty("username", database.username());
            row.addProperty("remote", database.remote());
            row.addProperty("created_at", database.createdAtMillis());
            databases.add(row);
        }
        answer.add("databases", databases);

        int backupCount = 0;
        long backupBytes = 0;
        try {
            for (String id : backups.idsWithBackups()) {
                backupCount += backups.list(id).size();
                backupBytes += backups.sizeOf(id);
            }
        } catch (IOException ignored) {
            // A backup directory that cannot be read is not a reason to fail the screen.
        }
        answer.addProperty("backups_total", backupCount);
        answer.addProperty("backup_bytes", backupBytes);

        List<UserStore.User> accounts = users.all();
        JsonArray people = new JsonArray();
        for (UserStore.User account : accounts) {
            JsonObject row = new JsonObject();
            row.addProperty("username", account.username());
            row.addProperty("email", account.email());
            row.addProperty("owner", account.owner());
            row.addProperty("admin", account.role() == UserStore.Role.ADMIN);
            row.addProperty("two_factor", account.hasTwoFactor());
            row.addProperty("created_at", account.createdAt());
            people.add(row);
        }
        answer.add("accounts", people);

        List<InviteStore.Invite> codes = invites.all();
        JsonArray invitations = new JsonArray();
        for (InviteStore.Invite invite : codes) {
            JsonObject row = new JsonObject();
            row.addProperty("code", invite.code());
            row.addProperty("uses_left", invite.maxUses() == 0 ? -1 : invite.remainingUses());
            row.addProperty("expires_at", invite.expiresAtMillis());
            row.addProperty("usable", invite.isUsable(System.currentTimeMillis()));
            invitations.add(row);
        }
        answer.add("invites", invitations);

        JsonArray entries = new JsonArray();
        for (ActivityLog.Entry entry : activity.recent("", 25)) {
            JsonObject row = new JsonObject();
            row.addProperty("event", entry.event());
            row.addProperty("description", entry.description());
            row.addProperty("server", entry.serverId());
            row.addProperty("when", entry.timestampMillis());
            row.addProperty("actor", entry.actorUsername());
            entries.add(row);
        }
        answer.add("activity", entries);
        json(response, 200, answer);
    }

    /**
     * The administration page, which is where the interface's own "Admin" link lands.
     *
     * <p>Pterodactyl's administration area is PHP rendered by the panel we do not ship, so that link used to
     * end on the interface's own 404. Everything this core can actually be asked to do is here instead, with
     * the numbers it works with: the servers, the databases they may use, the accounts and the invitation
     * codes they are made with, the audit log, and the settings this process is running under.
     */
    private void adminPage(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Optional<PanelTokens.Session> session = session(request);
        if (session.isEmpty()) {
            response.sendRedirect("/auth/login");
            return;
        }
        if (!session.orElseThrow().isAdmin()) {
            page(response, 403, "Admin", "<h1>Not yours to administer</h1><p class=\"lead\">This page belongs to"
                    + " the administrators of this core. A server you have access to is reachable from the panel"
                    + " itself.</p><div class=\"foot\"><a href=\"/\">Back to the panel</a></div>");
            return;
        }

        List<Instance> instances = core.instances();
        int live = (int) instances.stream()
                .filter(instance -> core.runtime(instance.id()).map(ServerRuntime::isAlive).orElse(false))
                .count();
        int backupCount = 0;
        long backupBytes = 0;
        try {
            for (String id : backups.idsWithBackups()) {
                backupCount += backups.list(id).size();
                backupBytes += backups.sizeOf(id);
            }
        } catch (IOException ignored) {
            // A backup directory we cannot read is not a reason to fail a page.
        }
        List<Database> allocated = databases.all();
        List<UserStore.User> accounts = users.all();
        List<InviteStore.Invite> codes = invites.all();

        StringBuilder body = new StringBuilder();
        body.append("<div class=\"head\"><h1>Admin</h1>")
                .append("<a class=\"primary\" href=\"/?new-server=1\">New Server</a></div>")
                .append("<p class=\"lead\">What this core is running and what it has handed out. Pterodactyl's")
                .append(" own administration area is PHP, so it is not part of this jar; these are the screens")
                .append(" that replace it.</p>");

        body.append("<div class=\"cards\">")
                .append(card("Servers", live + " running", instances.size() + " in total"))
                .append(card("Databases", databasesConfigured()
                                ? allocated.size() + " allocated"
                                : "not configured",
                        databasesConfigured()
                                ? "up to " + config.database().limitPerServer() + " per server"
                                : "set database.host in hydra-config.json"))
                .append(card("Backups", backupCount + " kept", humanBytes(backupBytes)))
                .append(card("Accounts", accounts.size() + " accounts", codes.size() + " invitation codes"))
                .append("</div>");

        body.append("<h2>Servers</h2><p class=\"lead\">State, limits, disk and backups of every server, on")
                .append(" <a href=\"/servers\">the servers screen</a>.</p>");

        body.append("<h2>Databases</h2>");
        if (localDatabase != null) {
            body.append("<p class=\"lead\">This core runs its own MariaDB ").append(LocalMariaDb.RELEASE)
                    .append(" out of <code>runtime/db/</code>. It is ")
                    .append(localDatabase.isRunning() ? "running now" : "started when the first database is created")
                    .append(", never at boot: the download is about 343 MB and the unpacked installation"
                            + " about 1.1 GB, and an installation that never allocates a database should pay"
                            + " neither.</p>");
        }
        if (!databasesConfigured()) {
            body.append("<p class=\"lead\">No MySQL host is configured, so servers cannot have databases and the")
                    .append(" interface keeps that screen hidden. Add a <b>database</b> section to")
                    .append(" <code>hydra-config.json</code> with the host, port, and the credentials of an")
                    .append(" account that may create databases and users.</p>");
        } else if (allocated.isEmpty()) {
            body.append("<p class=\"lead\">None yet. A server can create its own from the")
                    .append(" <b>Databases</b> screen in the panel, up to ")
                    .append(config.database().limitPerServer()).append(" per server.</p>");
        } else {
            Set<String> liveIds = Set.copyOf(instances.stream().map(Instance::id).toList());
            List<Database> orphans = allocated.stream()
                    .filter(database -> !liveIds.contains(database.instanceId()))
                    .toList();
            body.append("<p class=\"lead\">On ").append(escape(config.database().publicHostOr(
                            config.publicAddress())))
                    .append(':').append(config.database().publicPort()).append(", created from the panel's own")
                    .append(" Databases screen.</p>")
                    .append("<table><thead><tr><th>Database</th><th>Server</th><th>Endpoint</th>")
                    .append("<th>Username</th><th>Connections from</th><th>Created</th></tr></thead><tbody>");
            for (Database database : allocated) {
                body.append("<tr data-database=\"").append(escape(database.name())).append("\"><td>")
                        .append(escape(database.name())).append("</td><td>")
                        .append(escape(database.instanceId()))
                        .append(liveIds.contains(database.instanceId()) ? ""
                                : " <span class=\"tag\">server gone</span>")
                        .append("</td><td>")
                        .append(escape(database.host())).append(':').append(database.port()).append("</td><td>")
                        .append(escape(database.username())).append("</td><td>")
                        .append(escape(database.remote())).append("</td><td>")
                        .append(escape(humanTime(database.createdAtMillis()))).append("</td></tr>");
            }
            body.append("</tbody></table>");
            if (!orphans.isEmpty()) {
                // A database is dropped with the server that owned it, so one that is still here belongs to a
                // server that is gone: its deletion could not finish, most often because the host was down.
                body.append("<p class=\"lead\">The ").append(orphans.size()).append(" marked above belong to")
                        .append(" servers that no longer exist, so they are what is left of those deletions: the")
                        .append(" MySQL host did not answer when their server went. Their records are the only")
                        .append(" pointer left to them.</p>")
                        .append("<div class=\"actions\"><button type=\"button\" id=\"orphanDatabases\"")
                        .append(" style=\"background:#b91c1c;color:#fff\">Drop these ")
                        .append(orphans.size()).append(" database(s)</button>")
                        .append("<span class=\"hint\">Each one goes with the account that reached it.</span>")
                        .append("</div><div class=\"note\" id=\"orphanNote\"></div>");
            }
        }

        body.append("<h2>Accounts</h2>")
                .append("<table><thead><tr><th>Username</th><th>Email</th><th>Role</th><th>Two-factor</th>")
                .append("<th>Created</th></tr></thead><tbody>");
        for (UserStore.User account : accounts) {
            body.append("<tr><td>").append(escape(account.username()))
                    .append(account.owner() ? " <span class=\"tag\">owner</span>" : "")
                    .append("</td><td>").append(account.email().isEmpty() ? "&ndash;" : escape(account.email()))
                    .append("</td><td>").append(account.role() == UserStore.Role.ADMIN ? "administrator" : "user")
                    .append("</td><td>").append(account.hasTwoFactor() ? "yes" : "no")
                    .append("</td><td>").append(escape(humanTime(account.createdAt()))).append("</td></tr>");
        }
        body.append("</tbody></table>")
                .append("<div class=\"actions\"><button type=\"button\" id=\"invite\">Hand out an invitation</button>")
                .append("<span class=\"hint\">One code, one account; it stops working after seven days.</span>")
                .append("</div><div class=\"note\" id=\"inviteNote\"></div>");

        if (!codes.isEmpty()) {
            body.append("<table><thead><tr><th>Code</th><th>Uses left</th><th>Expires</th><th>State</th>")
                    .append("<th class=\"right\"></th></tr></thead><tbody>");
            for (InviteStore.Invite invite : codes) {
                body.append("<tr><td><code>").append(escape(invite.code())).append("</code></td><td>")
                        .append(invite.maxUses() == 0 ? "unlimited" : String.valueOf(invite.remainingUses()))
                        .append("</td><td>").append(invite.expiresAtMillis() == 0 ? "never"
                                : escape(humanTime(invite.expiresAtMillis())))
                        .append("</td><td>")
                        .append(invite.isUsable(System.currentTimeMillis()) ? "usable" : "spent or withdrawn")
                        .append("</td><td class=\"right\">")
                        .append("<button type=\"button\" class=\"link danger\" data-revoke=\"")
                        .append(escape(invite.code())).append("\">Withdraw</button></td></tr>");
            }
            body.append("</tbody></table>");
        }

        body.append("<h2>Recent activity</h2><table><thead><tr><th>When</th><th>Who</th><th>What</th>")
                .append("<th>Where</th></tr></thead><tbody>");
        for (ActivityLog.Entry entry : activity.recent("", 25)) {
            body.append("<tr><td>").append(escape(humanTime(entry.timestampMillis()))).append("</td><td>")
                    .append(escape(entry.actorUsername())).append("</td><td>")
                    .append(escape(entry.description())).append(" <span class=\"sub\">")
                    .append(escape(entry.event())).append("</span></td><td>")
                    .append(entry.serverId().isEmpty() ? "&ndash;" : escape(entry.serverId())).append("</td></tr>");
        }
        body.append("</tbody></table>");

        body.append("<h2>System</h2><table class=\"plain\">");
        row(body, "Build", String.valueOf(PanelServlet.class.getPackage().getImplementationVersion()));
        row(body, "Panel", escape(config.panelUrl().isEmpty() ? "(this address)" : config.panelUrl()));
        row(body, "Listening", escape(config.listenHost()) + ':' + config.listenPort());
        row(body, "Public address", escape(config.publicAddress().isEmpty() ? "(unknown)"
                : config.publicAddress()));
        row(body, "Game ports", config.primaryPort() + (config.ownedPorts().isEmpty() ? ""
                : " and " + config.ownedPorts()));
        row(body, "Memory ceiling", config.memoryLimitMb() == 0 ? "unknown" : config.memoryLimitMb() + " MB");
        row(body, "Java", escape(System.getProperty("java.version")) + " ("
                + escape(System.getProperty("java.vendor")) + ")");
        row(body, "Volume", escape(core.root().toString()) + " &middot; "
                + humanBytes(core.root().toFile().getUsableSpace()) + " free");
        row(body, "MySQL host", databasesConfigured()
                ? (config.database().isLocal()
                        ? "local MariaDB " + LocalMariaDb.RELEASE + " on port "
                                + config.database().publicPort() + " ("
                                + (localDatabase != null && localDatabase.isRunning()
                                        ? "running" : "not started yet") + ")"
                        : escape(config.database().host()) + ':' + config.database().port())
                : "not configured");
        body.append("</table>");

        body.append("<div class=\"foot\"><a href=\"/servers\">Servers</a> &middot; <a href=\"/\">Back to the")
                .append(" panel</a></div>");
        body.append(ADMIN_STYLES);
        body.append(ADMIN_SCRIPT);
        page(response, 200, "Admin", body.toString());
    }

    private static String card(String title, String headline, String detail) {
        return "<div class=\"card\"><div class=\"card-title\">" + escape(title) + "</div>"
                + "<div class=\"card-headline\">" + escape(headline) + "</div>"
                + "<div class=\"sub\">" + escape(detail) + "</div></div>";
    }

    private static void row(StringBuilder body, String name, String value) {
        body.append("<tr><th>").append(name).append("</th><td>").append(value).append("</td></tr>");
    }

    /** A timestamp an operator reads at a glance, in the server's own time zone. */
    private static String humanTime(long millis) {
        return java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
    }

    /** The administration page's own styling, kept next to it so a reader sees what it draws. */
    private static final String ADMIN_STYLES = "<style>"
            + ".head{display:flex;align-items:center;justify-content:space-between;gap:1rem}.head h1{margin:0}"
            + ".primary{display:inline-block;background:#2563eb;color:#fff;text-decoration:none;"
            + "padding:.55rem 1rem;border-radius:.25rem;font-size:.875rem;font-weight:600;white-space:nowrap}"
            + ".primary:hover{background:#1d4ed8}"
            + ".cards{display:flex;flex-wrap:wrap;gap:.75rem;margin:1.5rem 0 2rem}"
            + ".card{flex:1 1 12rem;background:#1f1f1f;border:1px solid #2e2e2e;border-radius:.35rem;padding:1rem}"
            + ".card-title{color:#a3a3a3;font-size:.7rem;text-transform:uppercase;letter-spacing:.05em}"
            + ".card-headline{font-size:1.25rem;font-weight:600;margin-top:.35rem}"
            + "h2{font-size:1.05rem;margin:2rem 0 .5rem}"
            + ".tag{background:#374151;border-radius:.2rem;padding:.05rem .4rem;font-size:.7rem;color:#d1d5db}"
            + ".actions{display:flex;align-items:center;gap:.75rem;margin-top:1rem}"
            + ".hint{color:#a3a3a3;font-size:.8rem}"
            + ".note{margin-top:1rem;padding:.75rem;border-radius:.25rem;background:#14532d;color:#bbf7d0;"
            + "font-size:.875rem;display:none;word-break:break-all}"
            + ".error{background:#7f1d1d;color:#fecaca}"
            + "table.plain th{width:12rem}"
            + "code{background:#1f1f1f;border-radius:.2rem;padding:.1rem .35rem}"
            + "</style>";

    private static final String ADMIN_SCRIPT = "<script>"
            + "const csrf = () => decodeURIComponent((document.cookie.match("
            + "/(?:^|; )XSRF-TOKEN=([^;]*)/) || ['', ''])[1]);"
            + "const note = document.getElementById('inviteNote');"
            + "const show = (message, kind) => { note.className = 'note' + (kind ? ' ' + kind : '');"
            + " note.style.display = 'block'; note.textContent = message; };"
            + "document.getElementById('invite').addEventListener('click', async () => {"
            + " show('Handing out a code...');"
            + " try {"
            + "  const response = await fetch('/api/client/invites', { method: 'POST',"
            + "   headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': csrf() },"
            + "   body: JSON.stringify({ max_uses: 1, expires_in_days: 7 }) });"
            + "  const payload = await response.json().catch(() => ({}));"
            + "  if (!response.ok) { throw new Error((payload.errors && payload.errors[0]"
            + "   && payload.errors[0].detail) || ('request failed: ' + response.status)); }"
            + "  window.location.href = payload.attributes.link;"
            + " } catch (failure) { show(failure.message, 'error'); }"
            + "});"
            + "for (const button of document.querySelectorAll('[data-revoke]')) {"
            + " button.addEventListener('click', async () => {"
            + "  button.disabled = true; show('Withdrawing ' + button.dataset.revoke + '...');"
            + "  try {"
            + "   const response = await fetch('/api/client/invites?code='"
            + "    + encodeURIComponent(button.dataset.revoke), { method: 'DELETE',"
            + "    headers: { 'X-XSRF-TOKEN': csrf() } });"
            + "   if (!response.ok) { throw new Error('request failed: ' + response.status); }"
            + "   window.location.reload();"
            + "  } catch (failure) { show(failure.message, 'error'); button.disabled = false; }"
            + " });"
            + "}"
            + "const orphan = document.getElementById('orphanDatabases');"
            + "if (orphan) {"
            + " const orphanNote = document.getElementById('orphanNote');"
            + " const tell = (message, kind) => { orphanNote.className = 'note' + (kind ? ' ' + kind : '');"
            + "  orphanNote.style.display = 'block'; orphanNote.textContent = message; };"
            + " orphan.addEventListener('click', async () => {"
            + "  orphan.disabled = true; tell('Dropping...');"
            + "  try {"
            + "   const response = await fetch('/api/client/databases/orphans', { method: 'DELETE',"
            + "    headers: { 'X-XSRF-TOKEN': csrf() } });"
            + "   const payload = await response.json().catch(() => ({}));"
            + "   if (!response.ok) { throw new Error('request failed: ' + response.status); }"
            + "   if (!payload.failed || payload.failed.length === 0) { window.location.reload(); return; }"
            + "   for (const name of payload.dropped) {"
            + "    const gone = document.querySelector('[data-database=\"' + name + '\"]');"
            + "    if (gone) { gone.remove(); }"
            + "   }"
            + "   tell('Dropped ' + payload.dropped.length + '; ' + payload.failed.join(', ')"
            + "    + ' could not be dropped: ' + payload.reason, 'error');"
            + "  } catch (failure) { tell(failure.message, 'error'); }"
            + "  orphan.disabled = false;"
            + " });"
            + "}"
            + "</script>";

    /**
     * Everything this core runs, in one place: state, limits, address, disk and backups, plus the backups of
     * servers that no longer exist - the one thing that would otherwise fill the volume where nobody looks.
     *
     * <p>There are no controls here on purpose. Creating and deleting a server are dialogs inside the
     * interface, where the operator is already looking at the thing he is about to create or remove; this is
     * the overview that answers "what is running, and how much of the disk is it using".
     */
    private void serversPage(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Optional<PanelTokens.Session> session = session(request);
        if (session.isEmpty()) {
            response.sendRedirect("/auth/login");
            return;
        }
        if (!session.orElseThrow().isAdmin()) {
            page(response, 403, "Servers", "<h1>Not yours to manage</h1><p class=\"lead\">Only an administrator"
                    + " can list or delete the servers on this node.</p>"
                    + "<div class=\"foot\"><a href=\"/\">Back to the panel</a></div>");
            return;
        }
        StringBuilder rows = new StringBuilder();
        for (Instance instance : core.instances()) {
            String status = core.runtime(instance.id())
                    .map(runtime -> runtime.state().wire())
                    .orElse(ServerState.OFFLINE.wire());
            int backupCount = backupCount(instance.id());
            rows.append("<tr><td><a href=\"/server/").append(escape(instance.id())).append("/console\">")
                    .append(escape(instance.name())).append("</a>")
                    .append("<div class=\"sub\">").append(escape(instance.id())).append(" &middot; ")
                    .append(roleOf(instance)).append("</div></td>")
                    .append("<td>").append(escape(status)).append("</td>")
                    .append("<td>").append(instance.memoryMb()).append(" MB / ")
                    .append(instance.cpus()).append(" cores</td>")
                    .append("<td>").append(escape(instance.bind().address())).append(':').append(instance.port())
                    .append("</td>")
                    .append("<td>").append(humanBytes(core.diskBytes(instance.id()))).append("</td>")
                    .append("<td>").append(backupCount == 0 ? "&ndash;" : backupCount + " &middot; "
                            + humanBytes(backups.sizeOf(instance.id()))).append("</td></tr>");
        }
        // Backups outlive the servers they belong to unless somebody says otherwise, so they are shown instead
        // of silently filling the volume.
        StringBuilder orphans = new StringBuilder();
        long orphanBytes = 0;
        int orphanCount = 0;
        try {
            for (String id : backups.idsWithBackups()) {
                boolean live = core.instances().stream().anyMatch(instance -> instance.id().equals(id));
                if (live) {
                    continue;
                }
                int count = backups.list(id).size();
                long size = backups.sizeOf(id);
                if (count == 0) {
                    continue;
                }
                orphanCount += count;
                orphanBytes += size;
                orphans.append("<tr><td>").append(escape(id)).append("</td><td>").append(count)
                        .append("</td><td>").append(humanBytes(size)).append("</td></tr>");
            }
        } catch (IOException ignored) {
            // A list we cannot read is not a reason to fail the page.
        }
        String body = "<div class=\"head\"><h1>Servers</h1>"
                + "<a class=\"primary\" href=\"/?new-server=1\">New Server</a></div>"
                + "<p class=\"lead\">Everything this core runs, and where its files are. Deleting a server stops"
                + " it, removes its folder and forgets it; its backups stay unless you say otherwise. New Server"
                + " opens the panel with its dialog already up, which is where the dialog lives.</p>"
                + (rows.length() == 0
                        ? "<p class=\"lead\">There are no servers yet.</p>"
                        : "<table><thead><tr><th>Server</th><th>State</th><th>Limits</th><th>Address</th>"
                                + "<th>Files</th><th>Backups</th></tr></thead><tbody>"
                                + rows + "</tbody></table>")
                + (orphans.length() == 0 ? ""
                        : "<h2 style=\"font-size:1.05rem;margin:2rem 0 .5rem\">Backups of servers that no longer"
                                + " exist</h2>"
                                + "<p class=\"lead\">Kept when their server was deleted. They still take"
                                + " " + humanBytes(orphanBytes) + " of the volume.</p>"
                                + "<table><thead><tr><th>Server</th><th>Backups</th><th>Size</th></tr></thead>"
                                + "<tbody>" + orphans + "</tbody></table>"
                                + "<button type=\"button\" id=\"orphans\" style=\"background:#b91c1c;"
                                + "color:#fff\">Delete these " + orphanCount + " backup(s)</button>"
                                + "<div class=\"note\" id=\"orphanNote\"></div>")
                + "<div class=\"foot\"><a href=\"/\">Back to the panel</a></div>"
                + "<style>.danger{color:#f87171;font-weight:600}"
                + ".head{display:flex;align-items:center;justify-content:space-between;gap:1rem}"
                + ".head h1{margin:0}"
                + ".primary{display:inline-block;background:#2563eb;color:#fff;text-decoration:none;"
                + "padding:.55rem 1rem;border-radius:.25rem;font-size:.875rem;font-weight:600;"
                + "white-space:nowrap}"
                + ".primary:hover{background:#1d4ed8}"
                + ".note{margin-top:1rem;padding:.75rem;border-radius:.25rem;font-size:.875rem;display:none}"
                + "</style>"
                + "<script>"
                + "const orphans = document.getElementById('orphans');"
                + "if (orphans) { const note = document.getElementById('orphanNote');"
                + " const show = (message) => { note.style.display = 'block'; note.textContent = message; };"
                + " orphans.addEventListener('click', async () => {"
                + "  orphans.disabled = true; show('Deleting...');"
                + "  try {"
                + "   const response = await fetch('/api/client/backups/orphans', { method: 'DELETE',"
                + " headers: { 'X-XSRF-TOKEN': decodeURIComponent((document.cookie.match("
                + "/(?:^|; )XSRF-TOKEN=([^;]*)/) || ['', ''])[1]) } });"
                + "   if (!response.ok) { throw new Error('request failed: ' + response.status); }"
                + "   window.location.reload();"
                + "  } catch (failure) { show(failure.message); orphans.disabled = false; }"
                + " }); }"
                + "</script>";
        page(response, 200, "Servers", body);
    }

    private int backupCount(String instanceId) {
        try {
            return backups.list(instanceId).size();
        } catch (IOException e) {
            return 0;
        }
    }

    /** One of our own pages: the same shape for every screen outside the bundled interface. */
    private void page(HttpServletResponse response, int status, String title, String body) throws IOException {
        String html = """
                <!DOCTYPE html>
                <html>
                <head>
                    <title>{{TITLE}} | HYDRA</title>
                    <meta charset="utf-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <style>
                        body { margin: 0; background: #171717; color: #e5e5e5;
                               font: 15px 'IBM Plex Sans', system-ui, sans-serif; }
                        .wrap { max-width: 60rem; margin: 0 auto; padding: 2.5rem 1.5rem 4rem; }
                        h1 { font-size: 1.5rem; margin: 0 0 .25rem; }
                        p.lead { color: #a3a3a3; margin: 0 0 1.5rem; font-size: .9rem; }
                        table { width: 100%; border-collapse: collapse; font-size: .9rem; }
                        th, td { text-align: left; padding: .6rem .5rem; border-bottom: 1px solid #262626;
                                 vertical-align: top; }
                        th { color: #a3a3a3; font-size: .7rem; text-transform: uppercase;
                             letter-spacing: .05em; font-weight: 600; }
                        td.right, th.right { text-align: right; }
                        .sub { color: #737373; font-size: .75rem; margin-top: .15rem; }
                        label { display: block; font-size: .75rem; text-transform: uppercase;
                                letter-spacing: .05em; color: #a3a3a3; margin: 1.25rem 0 .35rem; }
                        input { width: 100%; box-sizing: border-box; padding: .6rem .75rem; border-radius: .25rem;
                                background: #262626; border: 1px solid #404040; color: #e5e5e5;
                                font-size: .95rem; }
                        button { width: auto; margin-top: 1.25rem; padding: .55rem 1rem; border: 0;
                                 border-radius: .25rem; background: #404040; color: #e5e5e5;
                                 font-size: .875rem; font-weight: 600; cursor: pointer; }
                        button:hover { background: #4b5563; }
                        button:disabled { opacity: .6; cursor: progress; }
                        .note { margin-top: 1rem; padding: .75rem; border-radius: .25rem; font-size: .875rem;
                                display: none; }
                        .error { background: #7f1d1d; color: #fecaca; }
                        .ok { background: #14532d; color: #bbf7d0; }
                        a { color: #60a5fa; }
                        .foot { margin-top: 1.75rem; font-size: .875rem; color: #a3a3a3; }
                    </style>
                </head>
                <body><div class="wrap">{{BODY}}</div></body>
                </html>
                """;
        response.setStatus(status);
        response.setContentType("text/html; charset=utf-8");
        response.setCharacterEncoding("UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write(html.replace("{{TITLE}}", title).replace("{{BODY}}", body));
        writer.flush();
    }

    /** "proxy" or "server": what the operator calls it, not what the enum calls it. */
    private static String roleOf(Instance instance) {
        return instance.role() == Instance.Role.PROXY ? "proxy" : "server";
    }

    /** Escape for text that ends up in HTML: a server name is the operator's, not ours. */
    private static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String humanBytes(long bytes) {
        if (bytes <= 0) {
            return "0 B";
        }
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int unit = 0;
        double value = bytes;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(java.util.Locale.ROOT, value >= 10 || unit == 0 ? "%.0f %s" : "%.1f %s", value,
                units[unit]);
    }

    private static int intParameter(HttpServletRequest request, String name, int fallback) {
        try {
            String value = request.getParameter(name);
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Never silently truncate a port or a resource limit, or replace a malformed entry with a default. */
    private static int requiredInteger(JsonObject body, String field) {
        if (body.has(field) && body.get(field).isJsonPrimitive()) {
            try {
                return Integer.parseInt(body.get(field).getAsString().trim());
            } catch (NumberFormatException ignored) {
                // Use the same validation error for overflow and non-numeric values.
            }
        }
        throw new IllegalArgumentException(field + " must be a whole number.");
    }

    private static int integer(JsonObject body, String field, int fallback) {
        try {
            return body != null && body.has(field) && !body.get(field).isJsonNull()
                    ? body.get(field).getAsInt() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private ActivityLog.Actor actorOf(PanelTokens.Session who, HttpServletRequest request) {
        return new ActivityLog.Actor(who.userId(), who.username(),
                users.byId(who.userId()).map(UserStore.User::email).orElse(""), ipOf(request),
                presentedKey(request).isPresent());
    }

    /** The actor of a request whose key was refused before it became a session worth naming. */
    private ActivityLog.Actor actorForKey(ApiKeys.Check check, HttpServletRequest request) {
        Optional<UserStore.User> owner = users.byId(check.key().userId());
        return new ActivityLog.Actor(check.key().userId(),
                owner.map(UserStore.User::username).orElse("(unknown)"),
                owner.map(UserStore.User::email).orElse(""), ipOf(request), true);
    }

    /** The same, for a person who has not been given a session yet (a two-factor checkpoint). */
    private static ActivityLog.Actor actorOf(UserStore.User who, HttpServletRequest request) {
        return new ActivityLog.Actor(who.id(), who.username(), who.email(), ipOf(request), false);
    }

    /** Behind the host's proxy the real address is the first entry the panel was given. */
    private static String ipOf(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null && !forwarded.isBlank() ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }

    private void record(String event, String description, PanelTokens.Session who, HttpServletRequest request,
                        String serverId, Map<String, String> properties) {
        activity.record(event, description, actorOf(who, request), serverId, properties);
    }

    /**
     * Who else may use this server, and what they may do on it.
     *
     * <p>Two rules beyond the permission check: nobody may edit their own access through this
     * screen, and nobody may hand out a permission they do not hold themselves - otherwise a person
     * with "manage users" could promote themselves by grant.
     */
    private void subusersApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                             PanelTokens.Session who, String[] parts) throws IOException {
        if (!require(who, instance.id(), Permission.USERS, response)) {
            return;
        }
        String method = request.getMethod();
        String subuserId = parts.length > 2 ? parts[2] : "";
        try {
            if (subuserId.isEmpty()) {
                if ("GET".equals(method) || "HEAD".equals(method)) {
                    json(response, 200, subuserList(instance, who));
                    return;
                }
                if ("POST".equals(method)) {
                    JsonObject body = body(request);
                    UserStore.User target = findAccount(body);
                    if (target == null) {
                        fail(response, 422, "InvalidRequestException",
                                "No account with that email or name exists on this panel.");
                        return;
                    }
                    grantAccess(response, instance, who, target, body, false, request);
                    return;
                }
                fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                return;
            }
            if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                UserStore.User target = users.byId(subuserId).orElse(null);
                if (target == null || grants.permissionsFor(subuserId, instance.id()).isEmpty()) {
                    fail(response, 404, "NotFoundHttpException", "That account has no access to this server.");
                    return;
                }
                grantAccess(response, instance, who, target, body(request), true, request);
                return;
            }
            if ("DELETE".equals(method)) {
                if (!users.byId(subuserId).isPresent()) {
                    fail(response, 404, "NotFoundHttpException", "That account does not exist.");
                    return;
                }
                grants.revoke(subuserId, instance.id());
                record("server:subuser.delete", "Took access away", who, request, instance.id(), Map.of("user", users.byId(subuserId).map(UserStore.User::username).orElse(subuserId)));
                noContent(response);
                return;
            }
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
        } catch (IOException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
        }
    }

    private JsonObject subuserList(Instance instance, PanelTokens.Session who) {
        JsonArray data = new JsonArray();
        for (GrantStore.Grant grant : grants.forInstance(instance.id())) {
            users.byId(grant.userId()).ifPresent(user -> data.add(subuserObject(user, grant.permissions())));
        }
        return list("list", data, data.size(), Math.max(1, data.size()), 1);
    }

    /**
     * A list answer in the shape the interface's own pagination reads.
     *
     * <p>An empty {@code pagination} object is not harmless. The backups screen decides whether to offer
     * "Create backup" with {@code backupLimit > backups.backupCount}, and both numbers it compares come from
     * this meta - the limit from {@code feature_limits.backups}, the count from {@code meta.backup_count} - 
     * so a stubbed meta hides the button. {@code PaginationFooter} reads {@code pagination.total}, and a
     * missing one hides "N results" the same way. Callers that need more put it into {@code meta}.
     */
    private static JsonObject list(String object, JsonArray data, int total, int perPage, int page) {
        int per = Math.max(1, perPage);
        JsonObject pagination = new JsonObject();
        pagination.addProperty("total", total);
        pagination.addProperty("count", data.size());
        pagination.addProperty("per_page", per);
        pagination.addProperty("current_page", page);
        pagination.addProperty("total_pages", Math.max(1, (int) Math.ceil(total / (double) per)));
        JsonObject meta = new JsonObject();
        meta.add("pagination", pagination);
        JsonObject response = new JsonObject();
        response.addProperty("object", object);
        response.add("data", data);
        response.add("meta", meta);
        return response;
    }

    private void grantAccess(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                             UserStore.User target, JsonObject body, boolean update, HttpServletRequest request)
            throws IOException {
        if (target.id().equals(who.userId())) {
            fail(response, 422, "InvalidRequestException",
                    "You cannot change your own access to a server from this screen.");
            return;
        }
        Set<Permission> requested = PermissionCatalog.fromPanel(strings(body, "permissions"));
        for (Permission permission : requested) {
            if (!authorizer.can(who, instance.id(), permission)) {
                fail(response, 403, "AccessDeniedHttpException",
                        "You cannot grant a permission you do not hold yourself: " + permission.wire());
                return;
            }
        }
        grants.grant(target.id(), instance.id(), requested);
        record("server:subuser." + (update ? "update" : "create"),
                (update ? "Changed the access of " : "Gave access to ") + target.username(), who, request,
                instance.id(), Map.of("user", target.username()));
        json(response, 200, subuserObject(target, requested));
    }

    private UserStore.User findAccount(JsonObject body) {
        String email = string(body, "email", "");
        String username = string(body, "username", "");
        // The interface's subuser dialog calls this field "email"; with email switched off the
        // operator types a username there, and it is the username we look for.
        String typed = email.isBlank() ? username : email;
        Optional<UserStore.User> byName = users.byUsername(typed);
        if (byName.isPresent()) {
            return byName.get();
        }
        if (!username.isBlank() && users.byUsername(username).isPresent()) {
            return users.byUsername(username).orElseThrow();
        }
        if (config.email().enabled()) {
            return users.byEmail(email.isBlank() ? username : email).orElse(null);
        }
        return null;
    }

    private JsonObject subuserObject(UserStore.User user, Set<Permission> permissions) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("uuid", user.id());
        attributes.addProperty("username", user.username());
        attributes.addProperty("email", user.email());
        attributes.addProperty("image", gravatar(user.email()));
        attributes.addProperty("2fa_enabled", false);
        attributes.addProperty("created_at",
                java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.ofEpochMilli(user.createdAt())));
        JsonArray granted = new JsonArray();
        PermissionCatalog.toPanel(permissions).stream().sorted().forEach(granted::add);
        attributes.add("permissions", granted);
        JsonObject object = new JsonObject();
        object.addProperty("object", "subuser");
        object.add("attributes", attributes);
        return object;
    }

    /** The picture the interface shows next to a name, from the address when there is one. */
    private static String gravatar(String email) {
        if (email == null || email.isBlank()) {
            return "https://www.gravatar.com/avatar/00000000000000000000000000000000?s=64&d=mm";
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("MD5")
                    .digest(email.trim().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return "https://www.gravatar.com/avatar/" + hex + "?s=64&d=mm";
        } catch (java.security.NoSuchAlgorithmException e) {
            return "https://www.gravatar.com/avatar/00000000000000000000000000000000?s=64&d=mm";
        }
    }

    /**
     * Plugins and mods, per server: a search that already knows the server's loader and version, and an
     * install that puts the file where that loader reads it.
     *
     * <p>The keyless catalogue is Modrinth. CurseForge's keyless route serves metadata and page links but
     * no direct download, so it is not offered rather than offered and broken; an operator who wants it can
     * say so and the integration is the same shape.
     */
    private void marketplaceApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                                PanelTokens.Session who, String action, java.net.URI uri) throws IOException {
        // Installing a file is writing one.
        if (!require(who, instance.id(), Permission.FILES_WRITE, response)) {
            return;
        }
        String loader = modrinthLoader(instance.software());
        String gameVersion = instance.softwareVersion();
        switch (action) {
            case "search" -> {
                String query = queryParameter(uri, "q", "");
                String type = queryParameter(uri, "type", defaultProjectType(instance.software()));
                String wantedLoader = queryParameter(uri, "loader", loader);
                String wantedVersion = queryParameter(uri, "version", gameVersion);
                Marketplace.Source source = sourceOf(queryParameter(uri, "source", "modrinth"));
                try {
                    JsonArray data = new JsonArray();
                    for (Marketplace.Project project : marketplace.search(source, query, type, wantedLoader,
                            wantedVersion, 20, 0)) {
                        JsonObject item = new JsonObject();
                        item.addProperty("id", project.id());
                        item.addProperty("slug", project.slug());
                        item.addProperty("title", project.title());
                        item.addProperty("description", project.description());
                        item.addProperty("author", project.author());
                        item.addProperty("icon", project.iconUrl());
                        item.addProperty("downloads", project.downloads());
                        item.addProperty("type", project.projectType());
                        data.add(item);
                    }
                    JsonObject answer = new JsonObject();
                    answer.addProperty("object", "list");
                    answer.add("data", data);
                    json(response, 200, answer);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail(response, 502, "ProviderUnavailableException", "the catalogue was interrupted");
                } catch (IOException e) {
                    fail(response, 502, "ProviderUnavailableException",
                            "the catalogue could not be reached: " + e.getMessage());
                }
            }
            case "install" -> {
                JsonObject body = body(request);
                String projectId = string(body, "projectId", "").trim();
                if (projectId.isEmpty()) {
                    fail(response, 422, "InvalidRequestException", "no project was named");
                    return;
                }
                Marketplace.Source source = sourceOf(string(body, "source", "modrinth"));
                String directory = ServerLayout.contentDirectory(instance.software());
                try {
                    Optional<Marketplace.FileVersion> version = pickVersion(source, projectId, loader, gameVersion);
                    if (version.isEmpty()) {
                        fail(response, 422, "InvalidRequestException",
                                "that project has no file for " + instance.software() + " " + gameVersion);
                        return;
                    }
                    Marketplace.FileVersion file = version.orElseThrow();
                    core.installContent(instance.id(), file.fileName(), file.url(), file.sha1(), directory);
                    String message = "Installed " + file.fileName() + " into " + directory
                            + "; restart the server to load it.";
                    appendToConsole(instance.id(), "[hydra] " + message);
                    activity.record("server:marketplace.install", "Installed " + file.fileName(), actorOf(who, request),
                            instance.id(), Map.of("project", projectId, "version", file.versionNumber()));
                    JsonObject answer = new JsonObject();
                    answer.addProperty("status", message);
                    json(response, 200, answer);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail(response, 502, "ProviderUnavailableException", "the catalogue was interrupted");
                } catch (net.hydra.core.CoreException e) {
                    fail(response, e);
                } catch (IOException e) {
                    fail(response, 502, "ProviderUnavailableException",
                            "the file could not be installed: " + e.getMessage());
                }
            }
            default -> fail(response, 404, "NotFoundHttpException", "no such marketplace action: " + action);
        }
    }

    private Optional<Marketplace.FileVersion> pickVersion(Marketplace.Source source, String projectId, String loader,
                                                         String gameVersion) throws IOException, InterruptedException {
        return marketplace.best(source, projectId, loader, gameVersion);
    }

    /** Which catalogue a request means; anything unknown is Modrinth, which needs no key. */
    private static Marketplace.Source sourceOf(String value) {
        return "curseforge".equalsIgnoreCase(value == null ? "" : value.trim())
                ? Marketplace.Source.CURSEFORGE
                : Marketplace.Source.MODRINTH;
    }

    /** Modrinth's loader names, which are mostly ours: a Paper server reads plugins, a Fabric one mods. */
    private static String modrinthLoader(String software) {
        String loader = software == null ? "" : software.trim().toLowerCase(Locale.ROOT);
        return switch (loader) {
            case "purpur" -> "purpur";
            case "folia" -> "folia";
            case "velocity" -> "velocity";
            case "bungeecord" -> "bungeecord";
            case "vanilla" -> "";
            default -> loader;
        };
    }

    private static String defaultProjectType(String software) {
        return "mods".equals(ServerLayout.contentDirectory(software)) ? "mod" : "plugin";
    }

    private static String queryParameter(java.net.URI uri, String name, String fallback) {
        String query = uri.getQuery();
        if (query == null || query.isBlank()) {
            return fallback;
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                String value = java.net.URLDecoder.decode(pair.substring(equals + 1),
                        StandardCharsets.UTF_8);
                return value.isBlank() ? fallback : value;
            }
        }
        return fallback;
    }

    /**
     * Schedules: the interface's own screen for "restart this at 04:00 and back it up first".
     *
     * <p>Shape from the panel's transformer: a schedule carries its five cron fields separately, plus
     * {@code is_active}, {@code is_processing}, {@code only_when_online}, {@code last_run_at} and
     * {@code next_run_at}; its tasks are a related list with a sequence number and a payload.
     */
    private void schedulesApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                              PanelTokens.Session who, String[] parts) throws IOException {
        if (!require(who, instance.id(), Permission.SCHEDULES, response)) {
            return;
        }
        String method = request.getMethod();
        String scheduleId = parts.length > 2 ? parts[2] : "";
        String sub = parts.length > 3 ? parts[3] : "";
        try {
            if (scheduleId.isEmpty()) {
                if ("GET".equals(method) || "HEAD".equals(method)) {
                    json(response, 200, scheduleList(instance));
                    return;
                }
                if ("POST".equals(method)) {
                    Schedules.Schedule created = writeSchedule(instance, body(request), "");
                    activity.record("server:schedule.create", "Created the schedule \"" + created.name() + "\"",
                            actorOf(who, request), instance.id(), Map.of("cron", created.cron()));
                    json(response, 200, scheduleObject(created));
                    return;
                }
                fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                return;
            }
            Schedules.Schedule existing = schedules.byId(scheduleId)
                    .filter(schedule -> schedule.serverId().equals(instance.id()))
                    .orElse(null);
            if (existing == null) {
                fail(response, 404, "NotFoundHttpException", "That schedule does not exist.");
                return;
            }
            if ("GET".equals(method) || "HEAD".equals(method)) {
                json(response, 200, scheduleObject(existing));
                return;
            }
            if ("DELETE".equals(method)) {
                if ("tasks".equals(sub) && parts.length > 4) {
                    removeTask(instance, existing, parts[4]);
                    noContent(response);
                    return;
                }
                schedules.remove(scheduleId);
                activity.record("server:schedule.delete", "Deleted the schedule \"" + existing.name() + "\"",
                        actorOf(who, request), instance.id(), Map.of());
                noContent(response);
                return;
            }
            if ("POST".equals(method)) {
                if ("execute".equals(sub)) {
                    runScheduleNow(instance, existing);
                    json(response, 200, scheduleObject(schedules.byId(scheduleId).orElse(existing)));
                    return;
                }
                if ("tasks".equals(sub)) {
                    Schedules.Schedule updated = addTask(instance, existing, body(request));
                    activity.record("server:schedule.task", "Added a step to \"" + existing.name() + "\"",
                            actorOf(who, request), instance.id(), Map.of());
                    json(response, 200, scheduleObject(updated));
                    return;
                }
                Schedules.Schedule updated = writeSchedule(instance, body(request), scheduleId);
                activity.record("server:schedule.update", "Changed the schedule \"" + updated.name() + "\"",
                        actorOf(who, request), instance.id(), Map.of("cron", updated.cron()));
                json(response, 200, scheduleObject(updated));
                return;
            }
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
        } catch (CoreException e) {
            fail(response, e);
        } catch (IOException | IllegalArgumentException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
        }
    }

    /** Runs a schedule's steps now, in order, exactly as the timer would. */
    private void runScheduleNow(Instance instance, Schedules.Schedule schedule) throws IOException, CoreException {
        for (Schedules.Task task : schedule.tasks()) {
            runTask(instance, schedule, task);
        }
        schedules.ran(schedule.id(), System.currentTimeMillis());
    }

    private void runTask(Instance instance, Schedules.Schedule schedule, Schedules.Task task)
            throws IOException, CoreException {
        switch (task.action()) {
            case "command" -> core.command(instance.id(), task.payload());
            case "power" -> {
                String action = task.payload().trim().toLowerCase(Locale.ROOT);
                switch (action) {
                    case "start" -> core.start(instance.id());
                    case "stop" -> core.stop(instance.id(), Core.DEFAULT_STOP_GRACE);
                    case "restart" -> {
                        core.stop(instance.id(), Core.DEFAULT_STOP_GRACE);
                        core.start(instance.id());
                    }
                    case "kill" -> core.kill(instance.id());
                    default -> throw new IllegalArgumentException("a schedule cannot do power <" + action + ">");
                }
            }
            case "backup" -> {
                Backups.Backup backup = backups.create(instance.id(), core.instanceDirectory(instance.id()),
                        task.payload().isBlank() ? "scheduled-" + System.currentTimeMillis() : task.payload(),
                        "", false);
                appendToConsole(instance.id(), "[hydra] backup " + backup.name() + " created by a schedule");
            }
            default -> throw new IllegalArgumentException("a schedule cannot do <" + task.action() + ">");
        }
    }

    private Schedules.Schedule writeSchedule(Instance instance, JsonObject body, String existingId)
            throws IOException {
        String id = existingId.isEmpty() ? Schedules.newId() : existingId;
        Schedules.Schedule current = existingId.isEmpty() ? null : schedules.byId(existingId).orElse(null);
        String cron = cronFrom(body, current);
        String name = string(body, "name", current == null ? "schedule" : current.name());
        boolean active = body.has("is_active") ? body.get("is_active").getAsBoolean()
                : current == null || current.active();
        boolean onlyWhenOnline = body.has("only_when_online") ? body.get("only_when_online").getAsBoolean()
                : current != null && current.onlyWhenOnline();
        List<Schedules.Task> tasks = current == null ? List.of() : current.tasks();
        if (body.has("tasks") && body.get("tasks").isJsonArray()) {
            tasks = tasksFrom(body.getAsJsonArray("tasks"));
        }
        long now = System.currentTimeMillis();
        return schedules.put(new Schedules.Schedule(id, instance.id(), name, cron, active, onlyWhenOnline, tasks,
                current == null ? 0L : current.lastRunMillis(), 0L,
                current == null ? now : current.createdAtMillis(), now));
    }

    /** The interface sends the five fields flat; a nested {@code cron} object is accepted too. */
    private static String cronFrom(JsonObject body, Schedules.Schedule current) {
        JsonObject cron = body.has("cron") && body.get("cron").isJsonObject() ? body.getAsJsonObject("cron") : body;
        String[] fields = {"minute", "hour", "day_of_month", "month", "day_of_week"};
        String[] defaults = current == null ? new String[]{"0", "0", "*", "*", "*"} : current.cron().split("\\s+");
        StringBuilder expression = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            String value = cron.has(fields[i]) && !cron.get(fields[i]).isJsonNull()
                    ? cron.get(fields[i]).getAsString().trim()
                    : defaults[i];
            expression.append(expression.length() == 0 ? "" : " ").append(value.isEmpty() ? defaults[i] : value);
        }
        return expression.toString();
    }

    private static List<Schedules.Task> tasksFrom(JsonArray array) {
        List<Schedules.Task> tasks = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject task = element.getAsJsonObject();
            tasks.add(new Schedules.Task(Schedules.newId(), string(task, "action", ""),
                    string(task, "payload", ""), tasks.size() + 1,
                    task.has("continue_on_failure") && task.get("continue_on_failure").getAsBoolean()));
        }
        return tasks;
    }

    private Schedules.Schedule addTask(Instance instance, Schedules.Schedule schedule, JsonObject body)
            throws IOException {
        List<Schedules.Task> tasks = new ArrayList<>(schedule.tasks());
        tasks.add(new Schedules.Task(Schedules.newId(), string(body, "action", ""), string(body, "payload", ""),
                tasks.size() + 1,
                body.has("continue_on_failure") && body.get("continue_on_failure").getAsBoolean()));
        return republish(instance, schedule, tasks);
    }

    private void removeTask(Instance instance, Schedules.Schedule schedule, String taskId) throws IOException {
        List<Schedules.Task> remaining = new ArrayList<>();
        int sequence = 0;
        for (Schedules.Task task : schedule.tasks()) {
            if (!task.id().equals(taskId)) {
                remaining.add(new Schedules.Task(task.id(), task.action(), task.payload(), ++sequence,
                        task.continueOnFailure()));
            }
        }
        republish(instance, schedule, remaining);
    }

    private Schedules.Schedule republish(Instance instance, Schedules.Schedule schedule, List<Schedules.Task> tasks)
            throws IOException {
        return schedules.put(new Schedules.Schedule(schedule.id(), instance.id(), schedule.name(), schedule.cron(),
                schedule.active(), schedule.onlyWhenOnline(), tasks, schedule.lastRunMillis(), 0L,
                schedule.createdAtMillis(), System.currentTimeMillis()));
    }

    private JsonObject scheduleList(Instance instance) {
        JsonArray data = new JsonArray();
        for (Schedules.Schedule schedule : schedules.forServer(instance.id())) {
            data.add(scheduleObject(schedule));
        }
        JsonObject answer = new JsonObject();
        answer.addProperty("object", "list");
        answer.add("data", data);
        return answer;
    }

    private static JsonObject scheduleObject(Schedules.Schedule schedule) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("id", schedule.id());
        attributes.addProperty("name", schedule.name());
        String[] fields = schedule.cron().split("\\s+");
        JsonObject cron = new JsonObject();
        cron.addProperty("minute", fields[0]);
        cron.addProperty("hour", fields[1]);
        cron.addProperty("day_of_month", fields[2]);
        cron.addProperty("month", fields[3]);
        cron.addProperty("day_of_week", fields[4]);
        attributes.add("cron", cron);
        attributes.addProperty("is_active", schedule.active());
        attributes.addProperty("is_processing", false);
        attributes.addProperty("only_when_online", schedule.onlyWhenOnline());
        attributes.addProperty("last_run_at", schedule.lastRunMillis() == 0 ? null : atom(schedule.lastRunMillis()));
        attributes.addProperty("next_run_at", schedule.nextRunMillis() == 0 ? null : atom(schedule.nextRunMillis()));
        attributes.addProperty("created_at", atom(schedule.createdAtMillis()));
        attributes.addProperty("updated_at", atom(schedule.updatedAtMillis()));
        JsonArray tasks = new JsonArray();
        for (Schedules.Task task : schedule.tasks()) {
            JsonObject taskAttributes = new JsonObject();
            taskAttributes.addProperty("id", task.id());
            taskAttributes.addProperty("sequence_id", task.sequenceId());
            taskAttributes.addProperty("action", task.action());
            taskAttributes.addProperty("payload", task.payload());
            taskAttributes.addProperty("time_offset", 0);
            taskAttributes.addProperty("is_queued", false);
            taskAttributes.addProperty("continue_on_failure", task.continueOnFailure());
            taskAttributes.addProperty("created_at", atom(schedule.createdAtMillis()));
            taskAttributes.addProperty("updated_at", atom(schedule.updatedAtMillis()));
            JsonObject taskObject = new JsonObject();
            taskObject.addProperty("object", "schedule_task");
            taskObject.add("attributes", taskAttributes);
            tasks.add(taskObject);
        }
        JsonObject relationship = new JsonObject();
        relationship.addProperty("object", "list");
        relationship.add("data", tasks);
        JsonObject relationships = new JsonObject();
        relationships.add("tasks", relationship);
        JsonObject object = new JsonObject();
        object.addProperty("object", "server_schedule");
        object.add("attributes", attributes);
        object.add("relationships", relationships);
        return object;
    }

    /** The interface speaks ISO-8601 with an offset, which is what this is. */
    private static String atom(long millis) {
        return java.time.Instant.ofEpochMilli(millis).atOffset(java.time.ZoneOffset.UTC).toString();
    }

    /** The file manager: everything the interface's file screens call, over the instance directory. */
    private void filesApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                          PanelTokens.Session who, String action) throws IOException {
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
        if (!require(who, instance.id(), read ? Permission.FILES_READ : Permission.FILES_WRITE, response)) {
            return;
        }
        InstanceFiles files = new InstanceFiles(core.instanceDirectory(instance.id()));
        try {
            switch (action) {
                case "list" -> json(response, 200, fileList(files.list(parameter(request, "directory", "/"))));
                case "contents" -> {
                    String path = parameter(request, "file", "");
                    TextEncoding encoding = encodingOf(request, response);
                    if (encoding == null) {
                        return;
                    }
                    record("server:file.read", "Read " + path, who, request, instance.id(), Map.of("file", path));
                    text(response, files.readText(path, encoding));
                }
                case "write" -> {
                    String path = parameter(request, "file", "");
                    TextEncoding encoding = encodingOf(request, response);
                    if (encoding == null) {
                        return;
                    }
                    String content = readBody(request);
                    byte[] bytes = encoding.encode(content);
                    core.requireDiskRoom(instance, bytes.length, "saving " + path);
                    files.writeBytes(path, bytes);
                    record("server:file.write", "Edited " + path, who, request, instance.id(), Map.of("file", path));
                    noContent(response);
                }
                case "create-folder" -> {
                    JsonObject body = body(request);
                    String name = string(body, "name", "");
                    files.createDirectory(string(body, "root", "/"), name);
                    record("server:file.create-directory", "Created folder " + name, who, request, instance.id(),
                            Map.of("name", name));
                    noContent(response);
                }
                case "rename" -> {
                    JsonObject body = body(request);
                    String parent = string(body, "root", "/");
                    for (JsonObject move : objects(body, "files")) {
                        files.rename(parent, string(move, "from", ""), string(move, "to", ""));
                        record("server:file.rename", "Renamed " + string(move, "from", "") + " to "
                                + string(move, "to", ""), who, request, instance.id(),
                                Map.of("from", string(move, "from", ""), "to", string(move, "to", "")));
                    }
                    noContent(response);
                }
                case "copy" -> {
                    String location = string(body(request), "location", "");
                    core.requireDiskRoom(instance, java.nio.file.Files.size(files.resolveFile(location)),
                            "copying " + location);
                    files.copy(location);
                    record("server:file.copy", "Copied " + location, who, request, instance.id(),
                            Map.of("file", location));
                    noContent(response);
                }
                case "delete" -> {
                    JsonObject body = body(request);
                    List<String> names = strings(body, "files");
                    files.delete(string(body, "root", "/"), names);
                    record("server:file.delete", "Deleted " + String.join(", ", names), who, request, instance.id(),
                            Map.of("files", String.join(", ", names)));
                    noContent(response);
                }
                case "compress" -> {
                    JsonObject body = body(request);
                    List<String> names = strings(body, "files");
                    String root = string(body, "root", "/");
                    long uncompressed = 0L;
                    for (String name : names) {
                        uncompressed += java.nio.file.Files.size(files.resolveAny(
                                ("/".equals(root) ? "/" : root + "/") + name));
                    }
                    core.requireDiskRoom(instance, uncompressed, "archiving " + String.join(", ", names));
                    InstanceFiles.Entry archive = files.compress(root, names);
                    record("server:file.compress", "Compressed " + String.join(", ", names), who, request,
                            instance.id(), Map.of("files", String.join(", ", names)));
                    json(response, 200, fileObject(archive));
                }
                case "decompress" -> {
                    JsonObject body = body(request);
                    String archive = string(body, "file", "");
                    String root = string(body, "root", "/");
                    // The unpacked size is not known until it is unpacked, so the archive is the floor that is
                    // checked: an archive that does not fit in the free space cannot be made to fit by trying.
                    core.requireDiskRoom(instance, java.nio.file.Files.size(
                                    files.resolveAny(("/".equals(root) ? "/" : root + "/") + archive)),
                            "unpacking " + archive);
                    files.decompress(root, archive);
                    record("server:file.decompress", "Unpacked " + archive, who, request, instance.id(),
                            Map.of("file", archive));
                    noContent(response);
                }
                case "chmod" -> {
                    JsonObject body = body(request);
                    String parent = string(body, "root", "/");
                    for (JsonObject change : objects(body, "files")) {
                        files.chmod(parent, string(change, "file", ""), string(change, "mode", ""));
                        record("server:file.chmod", "Changed permissions on " + string(change, "file", ""), who,
                                request, instance.id(), Map.of("file", string(change, "file", ""),
                                        "mode", string(change, "mode", "")));
                    }
                    noContent(response);
                }
                case "download" -> {
                    String path = parameter(request, "file", "");
                    record("server:file.download", "Downloaded " + path, who, request, instance.id(),
                            Map.of("file", path));
                    json(response, 200, signedUrl(instance, who, "download", path));
                }
                case "upload" -> json(response, 200, signedUrl(instance, who, "upload", ""));
                default -> fail(response, 501, "NotImplementedException",
                        "this file action is not wired to the core yet: " + action);
            }
        } catch (net.hydra.core.TextEncoding.EncodingException e) {
            fail(response, 422, "ValidationException", e.getMessage());
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        } catch (IOException e) {
            fail(response, 400, "FileOperationException", e.getMessage());
        }
    }

    /** The character set a file request names, or null after the refusal has already been written. */
    private TextEncoding encodingOf(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        try {
            return TextEncoding.parse(parameter(request, "encoding", ""));
        } catch (IllegalArgumentException e) {
            fail(response, 422, "ValidationException", e.getMessage());
            return null;
        }
    }

    /**
     * The two URLs that carry their own credential, because the browser visits them directly: the
     * interface opens a download in a new tab and posts an upload with no Authorization header.
     */
    private void signedTransfer(HttpServletRequest request, HttpServletResponse response, String path)
            throws IOException {
        String token = parameter(request, "token", "");
        Optional<JsonObject> claims = Jwt.verify(panelSecret, token, System.currentTimeMillis());
        if (claims.isEmpty()) {
            fail(response, 403, "AccessDeniedHttpException", "This link has expired or is not valid.");
            return;
        }
        JsonObject verified = claims.orElseThrow();
        String serverId = verified.get("server_uuid").getAsString();
        Instance instance = core.instances().stream().filter(i -> i.id().equals(serverId)).findFirst().orElse(null);
        if (instance == null) {
            fail(response, 404, "NotFoundHttpException", "The requested server was not found.");
            return;
        }
        InstanceFiles files = new InstanceFiles(core.instanceDirectory(instance.id()));
        if (path.endsWith("/download")) {
            String file = verified.has("file_path") ? verified.get("file_path").getAsString() : "";
            try {
                Path target = files.resolveFile(file);
                long size = java.nio.file.Files.size(target);
                response.setStatus(200);
                response.setContentType("application/octet-stream");
                response.setHeader("Content-Disposition",
                        "attachment; filename=\"" + target.getFileName().toString().replace("\"", "") + "\"");
                response.setContentLengthLong(size);
                try (var in = java.nio.file.Files.newInputStream(target)) {
                    in.transferTo(response.getOutputStream());
                }
            } catch (IOException e) {
                fail(response, 400, "FileOperationException", e.getMessage());
            }
            return;
        }

        // Upload: the interface posts a form with one or more files to this URL.
        String directory = parameter(request, "directory", "/");
        try {
            jakarta.servlet.http.Part part = request.getPart("files");
            if (part == null) {
                fail(response, 422, "InvalidRequestException", "no file was sent");
                return;
            }
            String name = submittedName(part.getSubmittedFileName());
            if (name.isEmpty()) {
                fail(response, 422, "InvalidRequestException", "the file has no name");
                return;
            }
            core.requireDiskRoom(instance, Math.max(0L, part.getSize()), "uploading " + name);
            Path target = files.resolveForUpload(directory, name);
            try (var in = part.getInputStream()) {
                java.nio.file.Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            noContent(response);
        } catch (jakarta.servlet.ServletException e) {
            fail(response, 422, "InvalidRequestException", "the upload could not be read: " + e.getMessage());
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        } catch (IOException e) {
            fail(response, 400, "FileOperationException", e.getMessage());
        }
    }

    /** A browser may include a path in the file name; only the last segment is ours to keep. */
    private static String submittedName(String submitted) {
        if (submitted == null) {
            return "";
        }
        String normalised = submitted.replace('\\', '/');
        int slash = normalised.lastIndexOf('/');
        String name = slash >= 0 ? normalised.substring(slash + 1) : normalised;
        return name.replace("\u0000", "").trim();
    }

    private JsonObject signedUrl(Instance instance, PanelTokens.Session who, String kind, String file) {
        JsonObject claims = new JsonObject();
        claims.addProperty("server_uuid", instance.id());
        claims.addProperty("user_uuid", who.userId());
        if (!file.isEmpty()) {
            claims.addProperty("file_path", file);
        }
        claims.addProperty("exp", (System.currentTimeMillis() + WEBSOCKET_TOKEN_LIFETIME.toMillis()) / 1000L);
        JsonObject attributes = new JsonObject();
        attributes.addProperty("url", "/api/client/files/" + kind + "?token=" + Jwt.sign(panelSecret, claims));
        JsonObject object = new JsonObject();
        object.addProperty("object", "file_" + kind);
        object.add("attributes", attributes);
        return object;
    }

    private void noContent(HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    private void text(HttpServletResponse response, String content) throws IOException {
        response.setStatus(200);
        response.setContentType("text/plain; charset=utf-8");
        response.setCharacterEncoding("UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write(content);
        writer.flush();
    }

    private JsonObject fileObject(InstanceFiles.Entry entry) {
        return entryToJson("file_object", entry);
    }

    private JsonObject fileList(List<InstanceFiles.Entry> entries) {
        JsonArray data = new JsonArray();
        for (InstanceFiles.Entry entry : entries) {
            data.add(entryToJson("file_object", entry));
        }
        return list("list", data, data.size(), Math.max(1, data.size()), 1);
    }

    private JsonObject entryToJson(String object, InstanceFiles.Entry entry) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("name", entry.name());
        attributes.addProperty("mode", entry.mode());
        attributes.addProperty("mode_bits", entry.modeBits());
        attributes.addProperty("size", entry.size());
        attributes.addProperty("is_file", entry.isFile());
        attributes.addProperty("is_symlink", entry.kind() == InstanceFiles.Kind.SYMLINK);
        attributes.addProperty("mimetype", entry.mimeType());
        attributes.addProperty("created_at", java.time.format.DateTimeFormatter.ISO_INSTANT
                .format(java.time.Instant.ofEpochMilli(entry.createdAtMillis())));
        attributes.addProperty("modified_at", java.time.format.DateTimeFormatter.ISO_INSTANT
                .format(java.time.Instant.ofEpochMilli(entry.modifiedAtMillis())));
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("object", object);
        wrapper.add("attributes", attributes);
        return wrapper;
    }

    private JsonObject body(HttpServletRequest request) throws IOException {
        String raw = readBody(request);
        if (raw.isBlank()) {
            return new JsonObject();
        }
        try {
            return JsonParser.parseString(raw).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("the request body could not be read");
        }
    }

    private static List<JsonObject> objects(JsonObject body, String field) {
        List<JsonObject> items = new ArrayList<>();
        if (body.has(field) && body.get(field).isJsonArray()) {
            for (var element : body.getAsJsonArray(field)) {
                if (element.isJsonObject()) {
                    items.add(element.getAsJsonObject());
                }
            }
        }
        return items;
    }

    private static List<String> strings(JsonObject body, String field) {
        List<String> items = new ArrayList<>();
        if (body.has(field) && body.get(field).isJsonArray()) {
            for (var element : body.getAsJsonArray(field)) {
                items.add(element.getAsString());
            }
        }
        return items;
    }

    private static String parameter(HttpServletRequest request, String name, String fallback) {
        String value = request.getParameter(name);
        return value == null ? fallback : value;
    }

    private static String string(JsonObject body, String field, String fallback) {
        if (body != null && body.has(field) && !body.get(field).isJsonNull()) {
            return body.get(field).getAsString();
        }
        return fallback;
    }

    /**
     * Backups of one server: create, list, delete, lock, download and restore.
     *
     * <p>Creating runs in the background - a world can take minutes - and the interface sees a backup
     * that is not finished yet, then polls until it is. That is the same shape the panel expects.
     */
    private void backupsApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                            PanelTokens.Session who, String[] parts) throws IOException {
        if (!require(who, instance.id(), Permission.BACKUPS, response)) {
            return;
        }
        String method = request.getMethod();
        String uuid = parts.length > 2 ? parts[2] : "";
        String action = parts.length > 3 ? parts[3] : "";
        Path serverDirectory = core.instanceDirectory(instance.id());
        try {
            if (uuid.isEmpty()) {
                if ("GET".equals(method) || "HEAD".equals(method)) {
                    JsonArray data = new JsonArray();
                    for (Backups.Backup backup : backups.list(instance.id())) {
                        data.add(backupObject(backup));
                    }
                    // backup_count is what the screen compares against the limit: with it missing, the button
                    // that creates a backup is never drawn.
                    JsonObject body = list("list", data, data.size(), Math.max(1, data.size()), 1);
                    body.getAsJsonObject("meta").addProperty("backup_count", data.size());
                    json(response, 200, body);
                    return;
                }
                if ("POST".equals(method)) {
                    JsonObject body = body(request);
                    String name = string(body, "name", "");
                    String ignored = string(body, "ignored_files", "");
                    boolean locked = body.has("is_locked") && body.get("is_locked").getAsBoolean();
                    String id = instance.id();
                    String serverName = instance.name();
                    // Read on the request thread: the request object is recycled once the response is out.
                    ActivityLog.Actor actor = actorOf(who, request);
                    Thread worker = new Thread(() -> {
                        try {
                            Backups.Backup created = backups.create(id, serverDirectory, name, ignored, locked);
                            appendToConsole(id, "Backup \"" + created.name() + "\" completed ("
                                    + created.bytes() + " bytes)");
                            activity.record("server:backup.create", "Created backup \"" + created.name() + "\"",
                                    actor, id, Map.of("uuid", created.uuid()));
                        } catch (Exception e) {
                            appendToConsole(id, "Backup failed: " + e.getMessage());
                        }
                    }, "hydra-backup-" + id);
                    worker.setDaemon(true);
                    worker.start();
                    appendToConsole(id, "Backup started for " + serverName);
                    JsonObject pending = backupObject(new Backups.Backup("", instance.id(), name, List.of(), locked,
                            false, "", 0L, System.currentTimeMillis(), null, null));
                    response.setStatus(202);
                    json(response, 202, pending);
                    return;
                }
                fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                return;
            }
            if ("DELETE".equals(method)) {
                backups.delete(instance.id(), uuid);
                activity.record("server:backup.delete", "Deleted a backup", actorOf(who, request), instance.id(),
                        Map.of("uuid", uuid));
                noContent(response);
                return;
            }
            switch (action) {
                case "download" -> {
                    Path archive = backups.archiveOf(instance.id(), uuid);
                    response.setStatus(200);
                    response.setContentType("application/zip");
                    response.setHeader("Content-Disposition", "attachment; filename=\"" + uuid + ".zip\"");
                    response.setContentLengthLong(java.nio.file.Files.size(archive));
                    try (var in = java.nio.file.Files.newInputStream(archive)) {
                        in.transferTo(response.getOutputStream());
                    }
                }
                case "restore" -> {
                    int restored = backups.restore(instance.id(), uuid, serverDirectory);
                    appendToConsole(instance.id(), "Backup restored: " + restored + " files");
                    activity.record("server:backup.restore", "Restored a backup", actorOf(who, request),
                            instance.id(), Map.of("uuid", uuid, "files", String.valueOf(restored)));
                    noContent(response);
                }
                case "lock" -> {
                    backups.setLocked(instance.id(), uuid, true);
                    noContent(response);
                }
                default -> fail(response, 501, "NotImplementedException",
                        "this backup action is not wired to the core yet: " + action);
            }
        } catch (IOException e) {
            fail(response, 400, "BackupOperationException", e.getMessage());
        }
    }

    private JsonObject backupObject(Backups.Backup backup) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("uuid", backup.uuid());
        attributes.addProperty("name", backup.name());
        attributes.addProperty("ignored_files", String.join(",", backup.ignoredFiles()));
        attributes.addProperty("checksum", backup.checksum());
        attributes.addProperty("bytes", backup.bytes());
        attributes.addProperty("is_successful", backup.successful());
        attributes.addProperty("is_locked", backup.locked());
        attributes.addProperty("created_at",
                java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.ofEpochMilli(
                        backup.createdAtMillis())));
        if (backup.completedAtMillis() != null) {
            attributes.addProperty("completed_at", java.time.format.DateTimeFormatter.ISO_INSTANT
                    .format(java.time.Instant.ofEpochMilli(backup.completedAtMillis())));
        } else {
            attributes.add("completed_at", com.google.gson.JsonNull.INSTANCE);
        }
        JsonObject object = new JsonObject();
        object.addProperty("object", "backup");
        object.add("attributes", attributes);
        return object;
    }

    /**
     * Removes a server and everything that pointed at it.
     *
     * <p>What the server owned is not all treated alike. A backup is a copy of somebody's world, so it is kept
     * unless the operator says otherwise. A database is not a copy of anything - its schema is the only place
     * its data exists - and it sits on a MySQL host this core may share with other installations, so it goes
     * with the server unless the operator asks to keep it too; upstream drops it for the same reason.
     */
    private void deleteServer(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                              HttpServletRequest request) throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can delete a server.");
            return;
        }
        // A backup is a copy of somebody's world and the server that made it is going away, so it is kept
        // unless the operator says otherwise: deleting the only copy of a world by default is the kind of thing
        // nobody forgives. What is kept stays visible on the servers screen as an orphan.
        String flag = parameter(request, "delete_backups", "");
        boolean deleteBackups = "true".equalsIgnoreCase(flag) || "1".equals(flag);
        String keepFlag = parameter(request, "keep_databases", "");
        boolean keepDatabases = "true".equalsIgnoreCase(keepFlag) || "1".equals(keepFlag);
        try {
            List<Database> owned = databases.forInstance(instance.id());
            int keptBackups = backups.list(instance.id()).size();
            core.destroy(instance.id());
            grants.revokeForInstance(instance.id());
            if (deleteBackups) {
                backups.deleteAll(instance.id());
            }
            // A schedule for a server that no longer exists would fail every time it came round.
            schedules.removeForServer(instance.id());
            DatabasesDeletion fate = dropDatabases(owned, keepDatabases);
            activity.record("server:delete", "Deleted the server \"" + instance.name() + "\""
                            + (keptBackups == 0 ? ""
                                    : deleteBackups ? " and its " + keptBackups + " backup(s)"
                                            : "; its " + keptBackups + " backup(s) were kept")
                            + fate.describe(),
                    actorOf(who, request), "", Map.of("server", instance.id(),
                            "backups", deleteBackups ? "deleted" : "kept",
                            "databases", fate.summary()));
            noContent(response);
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        }
    }

    /**
     * Drops the databases a server owned.
     *
     * <p>Deleting a server is not allowed to fail because a MySQL host is not answering: by the time this runs
     * the files are already gone, and a deletion that refused to finish would leave the operator with half of
     * one and no way to complete it. What it does instead is keep the record of every database it could not
     * drop - that record is the only pointer left to a schema that still exists - and say so in the audit line.
     * The administration page is where those leftovers are finished off.
     */
    private DatabasesDeletion dropDatabases(List<Database> owned, boolean keep) {
        if (owned.isEmpty()) {
            return new DatabasesDeletion(0, 0, List.of(), "");
        }
        if (keep) {
            return new DatabasesDeletion(0, owned.size(), List.of(), "");
        }
        int dropped = 0;
        List<String> failed = new ArrayList<>();
        String reason = "";
        for (Database database : owned) {
            String refusal = dropOneDatabase(database);
            if (refusal.isEmpty()) {
                dropped++;
            } else {
                failed.add(database.name());
                reason = refusal;
            }
        }
        LocalMariaDb local = localDatabase;
        if (local != null && dropped > 0 && databases.all().isEmpty()) {
            // Nothing is left that could connect: the daemon that served those databases has nothing to serve.
            local.stop();
            System.out.println("[hydra] the last database was dropped; the local database server was stopped and"
                    + " starts again when a database is created");
        }
        return new DatabasesDeletion(dropped, 0, failed, reason);
    }

    /**
     * Starts the panel's own database server when this server has databases in it.
     *
     * <p>A server whose plugin connects to a database the moment it starts has to find that database running, and
     * a local one is stopped when nothing uses it. A failure is said and the server still starts: a database that
     * will not come up is not a reason to keep the game down, and the operator has the line to act on.
     */
    private void ensureLocalDatabaseFor(Instance instance) {
        LocalMariaDb local = localDatabase;
        if (local == null) {
            return;
        }
        boolean hasDatabases = databases.all().stream()
                .anyMatch(database -> instance.id().equals(database.instanceId()));
        if (!hasDatabases) {
            return;
        }
        try {
            local.bringUp();
        } catch (IOException | RuntimeException e) {
            System.out.println("[hydra] the local database this server needs did not start: " + e.getMessage()
                    + "; the server starts anyway");
        }
    }

    /**
     * Drops one database and the account that reached it, and forgets it.
     *
     * <p>The account goes first: an account with a grant left behind would reach a schema somebody may later
     * create under the same name, which is access nobody meant to hand out. Both statements are attempted even
     * if the first fails ({@code IF EXISTS} makes them safe to repeat), and an empty answer means it worked.
     */
    private String dropOneDatabase(Database database) {
        String refusal = "";
        try {
            mysql().dropUser(database.username(), database.remote());
        } catch (IOException | RuntimeException e) {
            refusal = messageOf(e);
        }
        try {
            mysql().dropDatabase(database.name());
        } catch (IOException | RuntimeException e) {
            if (refusal.isEmpty()) {
                refusal = messageOf(e);
            }
        }
        if (!refusal.isEmpty()) {
            return refusal;
        }
        try {
            databases.remove(database.instanceId(), database.id());
        } catch (UncheckedIOException e) {
            // The row is put back by the store when it cannot be saved, so nothing is forgotten by halves.
            return messageOf(e);
        }
        return "";
    }

    /** What a failure has to say, in a form an audit line can carry. */
    private static String messageOf(Exception failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.toString() : message;
    }

    /**
     * What became of the databases of a server that was just deleted.
     *
     * <p>{@code failed} names the databases that are still there, which is the same set whose records were
     * kept: a schema this core could not drop is a schema somebody still has to finish off.
     */
    private record DatabasesDeletion(int dropped, int kept, List<String> failed, String reason) {

        /** The clause the audit line continues with; empty when the server had no databases. */
        String describe() {
            StringBuilder text = new StringBuilder();
            if (dropped > 0) {
                text.append(" and its ").append(dropped).append(" database(s)");
            }
            if (kept > 0) {
                text.append("; its ").append(kept).append(" database(s) were kept");
            }
            if (!failed.isEmpty()) {
                text.append("; ").append(String.join(", ", failed)).append(" could not be dropped (")
                        .append(reason).append(')');
            }
            return text.toString();
        }

        /** The same story in the fields the activity log keeps for searching. */
        String summary() {
            if (dropped == 0 && kept == 0 && failed.isEmpty()) {
                return "none";
            }
            return dropped + " dropped, " + kept + " kept, " + failed.size() + " left";
        }
    }

    /**
     * Removes the backups of servers that no longer exist.
     *
     * <p>Keeping a deleted server's backups is the safe default, but it is not free: the archives sit in the
     * volume for ever unless somebody finishes the job. This is how the servers screen offers to.
     */
    private void deleteOrphanBackups(HttpServletResponse response, PanelTokens.Session who,
                                     HttpServletRequest request) throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can delete backups.");
            return;
        }
        try {
            List<String> live = core.instances().stream().map(Instance::id).toList();
            List<String> orphans = backups.idsWithBackups().stream()
                    .filter(id -> !live.contains(id))
                    .toList();
            long bytes = 0L;
            for (String orphan : orphans) {
                bytes += backups.sizeOf(orphan);
                backups.deleteAll(orphan);
            }
            activity.record("server:backup.orphans.delete",
                    "Deleted the backups of " + orphans.size() + " server(s) that no longer exist",
                    actorOf(who, request), "", Map.of("servers", String.join(", ", orphans)));
            JsonObject answer = new JsonObject();
            answer.addProperty("deleted", orphans.size());
            answer.addProperty("bytes", bytes);
            json(response, 200, answer);
        } catch (IOException e) {
            fail(response, 500, "ServerErrorException", "the backups could not be deleted: " + e.getMessage());
        }
    }

    /**
     * Removes the databases of servers that no longer exist.
     *
     * <p>A server's databases go with it, so this is only ever about the ones that could not be dropped at the
     * time: the MySQL host was not answering, or the core was stopped in the middle of it. Their records are
     * what makes them findable, which is why they are kept until the job is finished - this is how the
     * administration page finishes it. A host that still refuses is reported, not thrown: the answer names the
     * databases it could not drop, and those rows stay where the operator can see them.
     */
    private void deleteOrphanDatabases(HttpServletResponse response, PanelTokens.Session who,
                                       HttpServletRequest request) throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can delete databases.");
            return;
        }
        List<String> live = core.instances().stream().map(Instance::id).toList();
        List<Database> orphans = databases.all().stream()
                .filter(database -> !live.contains(database.instanceId()))
                .toList();
        List<String> dropped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        String reason = "";
        for (Database orphan : orphans) {
            String refusal = dropOneDatabase(orphan);
            if (refusal.isEmpty()) {
                dropped.add(orphan.name());
            } else {
                failed.add(orphan.name());
                reason = refusal;
            }
        }
        activity.record("server:database.orphans.delete",
                "Dropped " + dropped.size() + " database(s) of servers that no longer exist",
                actorOf(who, request), "", Map.of("databases", String.join(", ", dropped)));
        JsonArray droppedNames = new JsonArray();
        dropped.forEach(droppedNames::add);
        JsonArray failedNames = new JsonArray();
        failed.forEach(failedNames::add);
        JsonObject answer = new JsonObject();
        answer.add("dropped", droppedNames);
        answer.add("failed", failedNames);
        answer.addProperty("reason", reason);
        json(response, 200, answer);
    }

    /**
     * Reinstalls whatever software the server was created with, taking the newest build of the same
     * Minecraft version. Without the record of what was installed, "reinstall" would have to guess.
     */
    private void reinstall(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                           HttpServletRequest request) {
        if (!require(who, instance.id(), Permission.STARTUP, response)) {
            return;
        }
        if (instance.software().isEmpty()) {
            fail(response, 422, "InvalidRequestException",
                    "This server was not created from the software catalogue, so there is nothing to reinstall.");
            return;
        }
        if (installing.containsKey(instance.id())) {
            fail(response, 409, "ConflictHttpException", "An install is already running for this server.");
            return;
        }
        installInBackground(instance.id(), instance.software(), instance.softwareVersion(), "", who, request);
        noContent(response);
    }

    /** Answers 403 and returns false when the person may not do this; true means carry on. */
    private boolean require(PanelTokens.Session who, String instanceId, Permission permission,
                            HttpServletResponse response) {
        if (authorizer.can(who, instanceId, permission)) {
            return true;
        }
        fail(response, 403, "AccessDeniedHttpException",
                "You do not have permission to perform this action on this server.");
        return false;
    }

    /**
     * Refuses a start when the jar the server is pointed at is not there yet, with the reason an operator can act
     * on: an install that is still running is not a missing jar, and one that failed is a reinstall.
     */
    private boolean refuseStartWithoutCore(HttpServletResponse response, Instance instance) throws IOException {
        // Forge and NeoForge launch via @args. Core.start checks that file instead of a server jar.
        if (instance.launchMode() == net.hydra.core.LaunchMode.ARGS_FILE) {
            return false;
        }
        if (instance.jar() == null || instance.jar().isEmpty()
                || java.nio.file.Files.isRegularFile(core.instanceDirectory(instance).resolve(instance.jar()))) {
            return false;
        }
        String software = instance.software().isEmpty() ? ""
                : instance.software() + " " + instance.softwareVersion();
        if (installing.containsKey(instance.id())) {
            fail(response, 409, "ConflictHttpException", "The install of " + software + " is still running: this"
                    + " server starts as soon as it has its jar, and its console shows how far the install has got.");
        } else if (!software.isEmpty()) {
            fail(response, 409, "ConflictHttpException", "The install of " + software + " did not finish, so this"
                    + " server has no jar to start: reinstall it from this server's Settings screen.");
        } else {
            fail(response, 409, "ConflictHttpException", "This server has no jar: upload one into its folder and"
                    + " name it in Startup, or reinstall it.");
        }
        return true;
    }
    private void power(HttpServletResponse response, Instance instance, String body, PanelTokens.Session who,
                       HttpServletRequest request) throws IOException {
        String signal = string(body, "signal", "");
        try {
            switch (signal) {
                case "start" -> {
                    if (refuseStartWithoutCore(response, instance)) {
                        return;
                    }
                    ensureLocalDatabaseFor(instance);
                    warnWhenPaperStillNeedsItsVanillaJar(instance);
                    core.start(instance.id());
                }
                case "stop" -> core.stop(instance.id(), Core.DEFAULT_STOP_GRACE);
                case "restart" -> {
                    ensureLocalDatabaseFor(instance);
                    core.stop(instance.id(), Core.DEFAULT_STOP_GRACE);
                    core.start(instance.id());
                }
                case "kill" -> core.kill(instance.id());
                default -> {
                    fail(response, 422, "InvalidRequestException", "Unknown power signal <" + signal + ">.");
                    return;
                }
            }
            record("server:power." + signal, descriptionOf(signal), who, request, instance.id(),
                    Map.of("signal", signal));
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        }
    }

    private static String descriptionOf(String signal) {
        return switch (signal) {
            case "start" -> "Started the server";
            case "stop" -> "Stopped the server";
            case "restart" -> "Restarted the server";
            default -> "Killed the server";
        };
    }

    private void command(HttpServletResponse response, Instance instance, String body, PanelTokens.Session who,
                         HttpServletRequest request) throws IOException {
        String line = string(body, "command", "");
        if (line.isBlank()) {
            fail(response, 422, "InvalidRequestException", "A command must not be empty.");
            return;
        }
        try {
            core.command(instance.id(), line);
            record("server:console.command", "Sent a command to the console", who, request, instance.id(),
                    Map.of("command", line));
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        }
    }

    private void rename(HttpServletResponse response, Instance instance, String body, PanelTokens.Session who,
                        HttpServletRequest request) throws IOException {
        String name = string(body, "name", "");
        if (name.isBlank()) {
            fail(response, 422, "InvalidRequestException", "A server must keep a name.");
            return;
        }
        try {
            core.update(instance.withName(name).withDescription(string(body, "description", "")));
            record("server:settings.rename", "Renamed the server to " + name, who, request, instance.id(),
                    Map.of("name", name));
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        } catch (net.hydra.core.CoreException e) {
            fail(response, e);
        }
    }

    private void fail(HttpServletResponse response, net.hydra.core.CoreException e) {
        int status = switch (e.kind()) {
            case NOT_FOUND -> 404;
            case CONFLICT -> 409;
            case INVALID -> 422;
            case FAILED -> 500;
        };
        String code = switch (e.kind()) {
            case NOT_FOUND -> "NotFoundHttpException";
            case CONFLICT -> "ConflictHttpException";
            case INVALID -> "InvalidRequestException";
            case FAILED -> "ServerStateException";
        };
        fail(response, status, code, e.getMessage());
    }

    /** The single-server load: the object the dashboard renders plus what this person may do. */
    private JsonObject serverDetail(Instance instance, PanelTokens.Session who, HttpServletRequest request) {
        JsonObject detail = serverObject(instance, request);
        JsonObject meta = new JsonObject();
        meta.addProperty("is_server_owner", who.isAdmin());
        if (!who.isAdmin()) {
            JsonArray permissions = new JsonArray();
            PermissionCatalog.toPanel(authorizer.permissionsFor(who, instance.id()))
                    .forEach(permissions::add);
            meta.add("user_permissions", permissions);
        }
        detail.add("meta", meta);
        return detail;
    }

    /** Live numbers for the console page's graphs, shaped exactly as the interface reads them. */
    private JsonObject resources(Instance instance) {
        ServerRuntime runtime = core.runtime(instance.id()).orElse(null);
        ServerState state = runtime == null ? ServerState.OFFLINE : runtime.state();

        JsonObject attributes = new JsonObject();
        attributes.addProperty("current_state", state.wire());
        attributes.addProperty("is_suspended", false);
        attributes.add("resources", ServerStats.resources(core, instance, diskBytes(instance.id())));

        JsonObject object = new JsonObject();
        object.addProperty("object", "stats");
        object.add("attributes", attributes);
        return object;
    }

    /**
     * Disk usage, cached: the interface polls stats every few seconds, and walking a world's
     * directory tree that often would cost more than the server it is measuring.
     */
    private long diskBytes(String instanceId) {
        long now = System.currentTimeMillis();
        long[] cached = diskCache.get(instanceId);
        if (cached != null && now - cached[1] < DISK_CACHE_MILLIS) {
            return cached[0];
        }
        long size = core.diskBytes(instanceId);
        diskCache.put(instanceId, new long[]{size, now});
        return size;
    }

    /** A short-lived token the console websocket presents in its first frame. */
    private JsonObject websocketToken(Instance instance, PanelTokens.Session who, HttpServletRequest request) {
        JsonObject claims = new JsonObject();
        claims.addProperty("server_uuid", instance.id());
        claims.addProperty("user_uuid", who.userId());
        claims.addProperty("is_admin", who.isAdmin());
        JsonArray permissions = new JsonArray();
        PermissionCatalog.toPanel(authorizer.permissionsFor(who, instance.id())).forEach(permissions::add);
        claims.add("permissions", permissions);
        claims.addProperty("exp", (System.currentTimeMillis() + WEBSOCKET_TOKEN_LIFETIME.toMillis()) / 1000L);

        String scheme = request.isSecure() ? "wss" : "ws";
        String socket = scheme + "://" + request.getServerName() + ":" + request.getServerPort()
                + "/api/client/servers/" + instance.id() + "/ws";

        JsonObject data = new JsonObject();
        data.addProperty("token", Jwt.sign(panelSecret, claims));
        data.addProperty("socket", socket);

        JsonObject wrapper = new JsonObject();
        wrapper.add("data", data);
        return wrapper;
    }

    private String string(String body, String field, String fallback) {
        try {
            JsonObject parsed = JsonParser.parseString(body).getAsJsonObject();
            if (parsed.has(field) && !parsed.get(field).isJsonNull()) {
                return parsed.get(field).getAsString();
            }
        } catch (RuntimeException e) {
            return fallback;
        }
        return fallback;
    }

    /** The dashboard's server list, in the shape the interface's own transformer reads. */
    private JsonObject serverList(PanelTokens.Session session, HttpServletRequest request) {
        List<Instance> visible = authorizer.visible(session, core.instances());
        int perPage = 50;
        long wanted = visible.size();
        JsonArray data = new JsonArray();
        for (Instance instance : visible) {
            data.add(serverObject(instance, request));
        }
        JsonObject pagination = new JsonObject();
        pagination.addProperty("total", wanted);
        pagination.addProperty("count", data.size());
        pagination.addProperty("per_page", perPage);
        pagination.addProperty("current_page", 1);
        pagination.addProperty("total_pages", 1);
        JsonObject meta = new JsonObject();
        meta.add("pagination", pagination);

        JsonObject response = new JsonObject();
        response.addProperty("object", "list");
        response.add("data", data);
        response.add("meta", meta);
        return response;
    }

    /**
     * The address a player types, in the order that is most likely to work.
     *
     * <p>"0.0.0.0" is what the core binds inside the container, and showing that in the panel's address box
     * is showing something nobody can connect to. So: what the operator pinned, what the outward address was
     * found to be at boot, and otherwise the address they are reading the panel on right now - whatever they
     * typed into their browser reaches the panel, so it is the one address certain to be right.
     */
    private String connectAddressFor(Instance instance, HttpServletRequest request) {
        String known = PublicAddress.known();
        if (!known.isEmpty()) {
            return known;
        }
        String host = request == null ? "" : hostOf(request.getHeader("Host"));
        return host.isEmpty() ? instance.bind().address() : host;
    }

    /** The host part of a Host header, without the port and without anything that is not one. */
    private static String hostOf(String header) {
        if (header == null || header.isBlank()) {
            return "";
        }
        String value = header.trim();
        if (value.startsWith("[")) {
            int closing = value.indexOf(']');
            return closing > 0 ? value.substring(0, closing + 1) : "";
        }
        int colon = value.indexOf(':');
        String host = colon >= 0 ? value.substring(0, colon) : value;
        return host.matches("[A-Za-z0-9._-]{1,253}") ? host : "";
    }
    private JsonObject serverObject(Instance instance, HttpServletRequest request) {
        ServerRuntime runtime = core.runtime(instance.id()).orElse(null);
        ServerState state = runtime == null ? ServerState.OFFLINE : runtime.state();

        JsonObject limits = new JsonObject();
        limits.addProperty("memory", instance.memoryMb());
        limits.addProperty("swap", 0);
        // Zero is Pterodactyl's "unlimited", and it is what the interface shows as ∞.
        limits.addProperty("disk", instance.diskMb());
        limits.addProperty("io", 500);
        limits.addProperty("cpu", instance.cpus() * 100);
        limits.add("threads", null);

        JsonObject allocations = new JsonObject();
        allocations.addProperty("object", "list");
        allocations.add("data", allocationItems(instance, request));
        allocations.add("meta", new JsonObject());

        JsonObject variables = new JsonObject();
        variables.addProperty("object", "list");
        JsonArray variableData = new JsonArray();
        for (String key : VARIABLE_KEYS) {
            variableData.add(variableObject(key, instance));
        }
        variables.add("data", variableData);

        JsonObject relationships = new JsonObject();
        relationships.add("allocations", allocations);
        relationships.add("variables", variables);

        JsonObject features = new JsonObject();
        // Zero is Pterodactyl's "this server may not have one at all", which is exactly right when no MySQL
        // host is configured: the screen then hides itself instead of offering something that cannot work.
        // A core running its own MariaDB is configured, so its servers get the limit like any other.
        features.addProperty("databases", databasesConfigured() ? config.database().limitPerServer() : 0);
        features.addProperty("allocations", allocationLimit(instance));
        features.addProperty("backups", 3);

        JsonObject attributes = new JsonObject();
        attributes.addProperty("identifier", instance.id());
        attributes.addProperty("server_identifier", instance.id());
        attributes.addProperty("internal_id", Math.abs(instance.id().hashCode()));
        attributes.addProperty("__deprecated_uuid_short", instance.id());
        attributes.addProperty("uuid", instance.id());
        attributes.addProperty("name", instance.name());
        attributes.addProperty("description", instance.description());
        attributes.addProperty("node", "local");
        attributes.addProperty("is_node_under_maintenance", false);
        attributes.addProperty("skip_scripts", false);
        // Not the runtime state: 'status' is the panel's own transient state (installing, suspended,
        // restoring_backup) and the interface renders its "Restoring from Backup" screen for any value it does
        // not recognise. The live state travels over the websocket, as 'state' frames.
        if (installing.containsKey(instance.id())) {
            attributes.addProperty("status", "installing");
        } else {
            attributes.add("status", com.google.gson.JsonNull.INSTANCE);
        }
        attributes.addProperty("is_suspended", false);
        attributes.addProperty("is_installing", installing.containsKey(instance.id()));
        attributes.addProperty("is_transferring", false);
        attributes.addProperty("invocation", invocationOf(instance));
        attributes.addProperty("docker_image", "subprocess (no container image)");
        JsonArray eggFeatures = new JsonArray();
        attributes.add("egg_features", eggFeatures);
        attributes.add("limits", limits);
        attributes.add("feature_limits", features);
        attributes.add("relationships", relationships);

        JsonObject sftp = new JsonObject();
        sftp.addProperty("ip", config.listenHost());
        sftp.addProperty("port", config.listenPort());
        sftp.addProperty("username", "");
        attributes.add("sftp_details", sftp);

        JsonObject object = new JsonObject();
        object.addProperty("object", "server");
        object.add("attributes", attributes);
        return object;
    }

    /** The engines this configuration can create a database with right now. */
    private List<DatabaseEngines.Engine> availableEngines() {
        return DatabaseEngines.available(config.database());
    }

    /**
     * `GET /api/client/databases/engines`: what can be created here, and how far the fetching of a local engine
     * has got. The interface asks this to fill its engine picker and to draw the bar while one is fetched.
     */
    private void databaseEngines(HttpServletResponse response, PanelTokens.Session who) throws IOException {
        JsonArray data = new JsonArray();
        for (DatabaseEngines.Engine engine : availableEngines()) {
            JsonObject object = new JsonObject();
            object.addProperty("object", "database_engine");
            object.addProperty("id", engine.id());
            object.addProperty("name", engine.name());
            object.addProperty("kind", engine.kind().name().toLowerCase(Locale.ROOT));
            object.addProperty("local", engine.local());
            object.addProperty("note", engine.note());
            LocalMariaDb local = localDatabase;
            if (local != null && DatabaseEngines.MARIADB.equals(engine.id())) {
                object.addProperty("state", local.state().name().toLowerCase(Locale.ROOT));
                object.addProperty("ready", local.isReady());
                object.addProperty("received_bytes", local.receivedBytes());
                object.addProperty("total_bytes", local.totalBytes());
                if (!local.preparationError().isEmpty()) {
                    object.addProperty("error", local.preparationError());
                }
            } else {
                object.addProperty("state", "ready");
                object.addProperty("ready", true);
            }
            data.add(object);
        }
        json(response, 200, list("list", data, data.size(), Math.max(1, data.size()), 1));
    }

    /**
     * A database that is a file inside the server's own folder.
     *
     * <p>SQLite has no server to reach and no account to create: the plugin opens the file, so provisioning is the
     * file itself and the path an operator is told. It lives with the server, which is also where a plugin on that
     * server can see it.
     */
    private void createSqliteDatabase(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                      HttpServletRequest request, String requested) throws IOException {
        java.nio.file.Path directory = core.instanceDirectory(instance).resolve("databases").normalize();
        java.nio.file.Path file = directory.resolve(requested + ".db").normalize();
        if (!file.startsWith(directory)) {
            fail(response, 422, "ValidationException", "that name is not a file name");
            return;
        }
        try {
            java.nio.file.Files.createDirectories(directory);
            if (!java.nio.file.Files.exists(file)) {
                java.nio.file.Files.createFile(file);
            }
        } catch (IOException e) {
            fail(response, 500, "ServerErrorException", "the SQLite file could not be created: " + e.getMessage());
            return;
        }
        Database recorded = databases.record(instance.id(), "databases/" + requested + ".db", "", "", "",
                "(file)", 0, DatabaseEngines.SQLITE);
        activity.record("server:database.create", "Created the SQLite database " + recorded.name(),
                actorOf(who, request), instance.id(), Map.of("database", recorded.name(),
                        "engine", DatabaseEngines.SQLITE));
        json(response, 200, databaseObject(recorded, true));
    }

    /**
     * Every port this server may use, the primary one first, in the shape the interface reads.
     *
     * <p>An allocation's id is the port itself: on this node a port belongs to one server at a time, so it names
     * the allocation for as long as the server has it, and the only thing the interface ever does with the id is
     * hand it back to this core in a URL.
     */
    private JsonArray allocationItems(Instance instance, HttpServletRequest request) {
        JsonArray items = new JsonArray();
        items.add(allocationItem(instance, instance.port(), instance.portNotes(), true, request));
        for (Instance.Allocation extra : instance.allocations()) {
            items.add(allocationItem(instance, extra.port(), extra.notes(), false, request));
        }
        return items;
    }

    /** One allocation, as the Network screen reads it. */
    private JsonObject allocationItem(Instance instance, int port, String notes, boolean primary,
                                      HttpServletRequest request) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("id", port);
        // The address a player types. "0.0.0.0" is what the core binds inside the container, and showing it
        // in the panel's address box is showing something that cannot be connected to.
        attributes.addProperty("ip", connectAddressFor(instance, request));
        attributes.addProperty("ip_alias", "");
        attributes.addProperty("port", port);
        attributes.addProperty("notes", notes);
        attributes.addProperty("is_default", primary);
        JsonObject item = new JsonObject();
        item.addProperty("object", "allocation");
        item.add("attributes", attributes);
        return item;
    }

    /**
     * How many allocations this server may have: the ones it holds plus every port the container owns that no
     * server is using. That is the number the Network screen prints as the limit, and its "Create Allocation"
     * button is shown exactly while there is a port left to hand out.
     */
    private int allocationLimit(Instance instance) {
        return 1 + instance.allocations().size() + freeContainerPorts().size();
    }

    /**
     * The ports the container owns that no server uses, in the order the operator declared them.
     *
     * <p>{@code ownedPorts} is what the host maps into the container besides its main port; a port outside that
     * list is not reachable from the internet, so assigning it would be a promise this core cannot keep. The
     * panel's own port and the container's main port are never handed to a server either.
     */
    private List<Integer> freeContainerPorts() {
        Set<Integer> taken = reservedPorts();
        return config.ownedPorts().stream().filter(port -> !taken.contains(port)).toList();
    }

    private Set<Integer> reservedPorts() {
        Set<Integer> taken = new java.util.HashSet<>();
        taken.add(config.listenPort());
        taken.add(config.primaryPort());
        for (Instance one : core.instances()) {
            taken.add(one.port());
            for (Instance.Allocation allocation : one.allocations()) {
                taken.add(allocation.port());
            }
        }
        return taken;
    }

    /** The note on one of this server's ports, read back from what was just stored. */
    private static String notesOf(Instance instance, int port) {
        if (port == instance.port()) {
            return instance.portNotes();
        }
        return instance.allocations().stream()
                .filter(allocation -> allocation.port() == port)
                .map(Instance.Allocation::notes)
                .findFirst()
                .orElse("");
    }

    private static boolean hasAllocation(Instance instance, int port) {
        return port == instance.port()
                || instance.allocations().stream().anyMatch(allocation -> allocation.port() == port);
    }

    private static int allocationPort(String id) {
        try {
            return Integer.parseInt(id.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * The Network screen: the ports this server may use.
     *
     * <p>The shapes are Pterodactyl's own, because the screen is: a list is {@code {object:"list", data:[…]}}, the
     * create, the note and the promotion answer with the single allocation, and a deletion answers 204. A port
     * that belongs to another server is not found rather than forbidden, which is what the interface's own
     * middleware answers upstream.
     */
    private void networkApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                            PanelTokens.Session who, String[] parts) throws IOException {
        if (!require(who, instance.id(), Permission.ALLOCATIONS, response)) {
            return;
        }
        String method = request.getMethod();
        String section = parts.length > 2 ? parts[2] : "";
        String requested = parts.length > 3 ? parts[3] : "";
        String action = parts.length > 4 ? parts[4] : "";
        if (!"allocations".equals(section)) {
            fail(response, 404, "NotFoundHttpException", "The requested resource was not found.");
            return;
        }
        try {
            if (requested.isEmpty()) {
                if ("GET".equals(method) || "HEAD".equals(method)) {
                    JsonArray data = allocationItems(instance, request);
                    json(response, 200, list("list", data, data.size(), Math.max(1, data.size()), 1));
                    return;
                }
                if ("POST".equals(method)) {
                    createAllocation(response, instance, who, request);
                    return;
                }
                fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                return;
            }
            int port = allocationPort(requested);
            if (port <= 0 || !hasAllocation(instance, port)) {
                fail(response, 404, "NotFoundHttpException", "No allocation with that id exists for this server.");
                return;
            }
            if ("POST".equals(method) && "primary".equals(action)) {
                promoteAllocation(response, instance, who, request, port);
                return;
            }
            if ("POST".equals(method) && action.isEmpty()) {
                noteAllocation(response, instance, who, request, port);
                return;
            }
            if (("PUT".equals(method) || "PATCH".equals(method)) && action.isEmpty()) {
                changeAllocationPort(response, instance, who, request, port);
                return;
            }
            if ("DELETE".equals(method) && action.isEmpty()) {
                deleteAllocation(response, instance, who, request, port);
                return;
            }
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
        } catch (CoreException e) {
            fail(response, e);
        } catch (IllegalArgumentException e) {
            fail(response, 422, "ValidationException", e.getMessage());
        }
    }

    /** Hands this server the next port the container owns that nobody is using. */
    private void createAllocation(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                  HttpServletRequest request) throws IOException, CoreException {
        List<Integer> free = freeContainerPorts();
        if (free.isEmpty()) {
            String detail = config.ownedPorts().isEmpty()
                    ? "this container owns no extra ports. Declare the ports the host maps into it as ownedPorts"
                            + " in " + net.hydra.core.CoreConfig.CONFIG_FILE_NAME + " (or HYDRA_OWNED_PORTS),"
                            + " and then create an allocation again"
                    : "every port this container owns is already assigned to a server";
            fail(response, 400, "DisplayException", "Cannot assign additional allocations to this server: " + detail);
            return;
        }
        int port = free.get(0);
        Instance updated = core.update(instance.id(), current -> current.withAllocation(port, ""));
        activity.record("server:allocation.create", "Assigned port " + port + " to " + updated.name(),
                actorOf(who, request), updated.id(), Map.of("allocation", String.valueOf(port)));
        json(response, 200, allocationItem(updated, port, "", false, request));
    }

    /** Rewrites the note an operator keeps next to a port. The port itself is not touched. */
    private void noteAllocation(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                HttpServletRequest request, int port) throws IOException, CoreException {
        JsonObject body = body(request);
        String notes = body.has("notes") && !body.get("notes").isJsonNull() ? string(body, "notes", "") : "";
        if (notes.length() > 255) {
            fail(response, 422, "ValidationException", "The notes may not be longer than 255 characters.");
            return;
        }
        Instance updated = core.update(instance.id(), current -> current.withAllocationNotes(port, notes));
        activity.record("server:allocation.notes", "Changed the note on port " + port + " of " + updated.name(),
                actorOf(who, request), updated.id(), Map.of("allocation", String.valueOf(port)));
        json(response, 200, allocationItem(updated, port, notesOf(updated, port), port == updated.port(), request));
    }

    /**
     * Moves one of the server's ports to another number.
     *
     * <p>An allocation is named by its port, so changing it is a move: the old number is free for any server at
     * once, and the new one has to be free for this one - not the panel's own port and not a port another server
     * holds, which is refused with that server named. A number the server itself already has is refused too: the
     * screen has a separate button for making one of its ports the primary one. The files that carry the port
     * (server.properties) follow at once; a running server takes the new number on its next restart, the same
     * rule every other setting of a running server follows here.
     */
    private void changeAllocationPort(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                      HttpServletRequest request, int port) throws IOException, CoreException {
        JsonObject body = body(request);
        int newPort = requiredInteger(body, "port");
        if (newPort < 1 || newPort > 65535) {
            fail(response, 422, "ValidationException", "The port must be a number between 1 and 65535.");
            return;
        }
        boolean primary = port == instance.port();
        if (newPort == port) {
            json(response, 200, allocationItem(instance, port, notesOf(instance, port), primary, request));
            return;
        }
        if (newPort == config.listenPort()) {
            fail(response, 422, "ValidationException", "Port " + newPort + " is where the panel itself listens.");
            return;
        }
        for (Instance other : core.instances()) {
            if (other.id().equals(instance.id())) {
                continue;
            }
            boolean held = other.port() == newPort
                    || other.allocations().stream().anyMatch(allocation -> allocation.port() == newPort);
            if (held) {
                fail(response, 409, "ConflictHttpException",
                        "Port " + newPort + " is already used by server <" + other.id() + ">.");
                return;
            }
        }
        Instance updated = core.update(instance.id(), current -> {
            if (hasAllocation(current, newPort)) {
                throw new IllegalArgumentException("Port " + newPort + " already belongs to this server.");
            }
            return current.port() == port ? current.withPort(newPort)
                    : current.withoutAllocation(port).withAllocation(newPort, notesOf(current, port));
        });
        activity.record("server:allocation.move", "Moved port " + port + " of " + updated.name() + " to " + newPort,
                actorOf(who, request), updated.id(),
                Map.of("allocation", String.valueOf(port), "port", String.valueOf(newPort)));
        json(response, 200, allocationItem(updated, newPort, notesOf(updated, newPort), newPort == updated.port(),
                request));
    }

    /**
     * Makes another of the server's ports the one that faces the world.
     *
     * <p>The port written into server.properties follows it, and a running server keeps its old one until it is
     * restarted - the same rule every other setting of a running server follows here.
     */
    private void promoteAllocation(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                   HttpServletRequest request, int port) throws IOException, CoreException {
        if (port == instance.port()) {
            json(response, 200, allocationItem(instance, port, instance.portNotes(), true, request));
            return;
        }
        Instance updated = core.update(instance.id(), current -> current.withPrimaryAllocation(port));
        activity.record("server:allocation.primary", "Made port " + port + " the primary port of " + updated.name(),
                actorOf(who, request), updated.id(), Map.of("allocation", String.valueOf(port)));
        json(response, 200, allocationItem(updated, port, notesOf(updated, port), true, request));
    }

    /** Releases one of the extra ports. The primary one is refused: something has to face the world. */
    private void deleteAllocation(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                  HttpServletRequest request, int port) throws IOException, CoreException {
        if (port == instance.port()) {
            fail(response, 400, "DisplayException", "You cannot delete the primary allocation for this server.");
            return;
        }
        Instance updated = core.update(instance.id(), current -> current.withoutAllocation(port));
        activity.record("server:allocation.delete", "Released port " + port + " from " + updated.name(),
                actorOf(who, request), updated.id(), Map.of("allocation", String.valueOf(port)));
        noContent(response);
    }

    /**
     * Databases, one per server, on the MySQL host this core is pointed at - or, in local mode, on the
     * MariaDB this core runs itself.
     *
     * <p>This is the one part of Pterodactyl's client area that needs a database server: upstream's panel
     * reaches one over the network as an administrator, and this core does the same. Which server is
     * {@link MySqlAdmin}'s problem and never this method's - the panel's contract, the statements and the
     * permissions are identical whether the host is somebody else's MySQL or a MariaDB this core
     * provisioned into its own volume. Nothing here talks SQL directly.
     *
     * <p>The shapes are the ones the interface reads: a list is {@code {object:"list", data:[…]}}, a create and
     * a rotate answer with the single item, a delete answers 204, and the password travels inside
     * {@code relationships.password} because that is where the interface looks for it.
     */
    private void databasesApi(HttpServletRequest request, HttpServletResponse response, Instance instance,
                              PanelTokens.Session who, String[] parts) throws IOException {
        if (!databasesConfigured()) {
            // Saying so is better than an empty list: the screen exists, and the reason it cannot work is
            // something the operator can fix in the configuration.
            fail(response, 501, "NotImplementedException",
                    "no MySQL host is configured for this core, so this server cannot have a database yet");
            return;
        }
        if (!require(who, instance.id(), Permission.DATABASES, response)) {
            return;
        }
        String method = request.getMethod();
        String uuid = parts.length > 2 ? parts[2] : "";
        String action = parts.length > 3 ? parts[3] : "";
        // Our DATABASES permission is one decision, not five: whoever may manage this server's databases may
        // also see the password of one, which is what the interface asks with database.view_password.
        boolean maySeePassword = true;
        try {
            if (uuid.isEmpty()) {
                if ("GET".equals(method) || "HEAD".equals(method)) {
                    JsonArray data = new JsonArray();
                    for (Database database : databases.forInstance(instance.id())) {
                        data.add(databaseObject(database, maySeePassword));
                    }
                    json(response, 200, list("list", data, data.size(), Math.max(1, data.size()), 1));
                    return;
                }
                if ("POST".equals(method)) {
                    JsonObject body = body(request);
                    createDatabase(response, instance, who, request, body);
                    return;
                }
                fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
                return;
            }
            Database database = databases.find(instance.id(), uuid).orElse(null);
            if (database == null) {
                // The interface's own middleware answers 404 for a database that belongs to another server.
                fail(response, 404, "NotFoundHttpException", "No database with that id exists for this server.");
                return;
            }
            if ("DELETE".equals(method)) {
                deleteDatabase(response, instance, who, request, database);
                return;
            }
            if ("POST".equals(method) && "rotate-password".equals(action)) {
                rotateDatabasePassword(response, instance, who, request, database);
                return;
            }
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
        } catch (IOException e) {
            fail(response, 502, "BadGatewayHttpException", "the MySQL host refused: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            fail(response, 422, "ValidationException", e.getMessage());
        }
    }

    private void createDatabase(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                HttpServletRequest request, JsonObject body) throws IOException {
        String requested = string(body, "database", "");
        String remote = string(body, "remote", "%");
        if (requested == null || !requested.matches("[A-Za-z0-9_.-]{3,48}")) {
            fail(response, 422, "ValidationException",
                    "The database name should only contain alphanumeric characters, underscores, dashes, and/or"
                            + " periods, and be between 3 and 48 characters.");
            return;
        }
        int limit = config.database().limitPerServer();
        List<Database> existing = databases.forInstance(instance.id());
        if (existing.size() >= limit) {
            fail(response, 400, "DisplayException",
                    "Cannot create additional databases on this server: limit has been reached.");
            return;
        }
        String name = Databases.nameFor(instance.id(), requested);
        for (Database other : existing) {
            if (other.name().equalsIgnoreCase(name)) {
                fail(response, 422, "ValidationException",
                        "The database name you have selected is already in use by this server.");
                return;
            }
        }
        String engine = string(body, "engine", DatabaseEngines.defaultFor(config.database()));
        if (availableEngines().stream().noneMatch(candidate -> candidate.id().equals(engine))) {
            fail(response, 422, "ValidationException", "This core cannot create a " + engine + " database here."
                    + " The engines it can are: " + availableEngines().stream()
                            .map(DatabaseEngines.Engine::id).toList());
            return;
        }
        if (DatabaseEngines.SQLITE.equals(engine)) {
            createSqliteDatabase(response, instance, who, request, requested);
            return;
        }
        if (DatabaseEngines.MARIADB.equals(engine) && localDatabase != null && !localDatabase.isReady()) {
            // The engine is fetched the first time somebody asks for it, and the panel watches it happen: a
            // request that waited minutes would be answered to a browser that had long since given up.
            LocalMariaDb.State state = localDatabase.prepareAsync();
            JsonObject answer = new JsonObject();
            answer.addProperty("object", "database_engine_prepare");
            answer.addProperty("engine", engine);
            answer.addProperty("state", state.name().toLowerCase(Locale.ROOT));
            answer.addProperty("received_bytes", localDatabase.receivedBytes());
            answer.addProperty("total_bytes", localDatabase.totalBytes());
            if (!localDatabase.preparationError().isEmpty()) {
                answer.addProperty("error", localDatabase.preparationError());
            }
            json(response, 202, answer);
            return;
        }
        String username = mysql().usernameFor(instance.id());
        String password = mysql().newPassword();
        mysql().createDatabase(name);
        try {
            mysql().createUser(username, remote, password);
            mysql().grant(name, username, remote);
        } catch (IOException e) {
            // Half a database is worse than none: the account is useless without its grant, and the schema
            // would be a name nobody can reach.
            try {
                mysql().dropUser(username, remote);
            } catch (IOException ignored) {
                // The operator sees the original failure; a leftover account is the lesser problem.
            }
            mysql().dropDatabase(name);
            throw e;
        }
        Database recorded = databases.record(instance.id(), name, remote, username, password,
                config.database().publicHostOr(config.publicAddress()), config.database().publicPort(), engine);
        activity.record("server:database.create", "Created the database " + recorded.name(),
                actorOf(who, request), instance.id(), Map.of("database", recorded.name(),
                        "username", recorded.username()));
        json(response, 200, databaseObject(recorded, true));
    }

    private void rotateDatabasePassword(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                        HttpServletRequest request, Database database) throws IOException {
        String password = mysql().newPassword();
        mysql().alterPassword(database.username(), database.remote(), password);
        Database rotated = databases.replacePassword(instance.id(), database.id(), password);
        activity.record("server:database.rotate", "Rotated the password of " + rotated.name(),
                actorOf(who, request), instance.id(), Map.of("database", rotated.name()));
        json(response, 200, databaseObject(rotated, true));
    }

    private void deleteDatabase(HttpServletResponse response, Instance instance, PanelTokens.Session who,
                                HttpServletRequest request, Database database) throws IOException {
        mysql().dropUser(database.username(), database.remote());
        mysql().dropDatabase(database.name());
        databases.remove(instance.id(), database.id());
        activity.record("server:database.delete", "Deleted the database " + database.name(),
                actorOf(who, request), instance.id(), Map.of("database", database.name()));
        noContent(response);
    }

    /**
     * The item the interface reads, with the password where it looks for it.
     *
     * <p>{@code host} is per database rather than global: upstream reaches it from the host record the database
     * lives on, and a core that answered with one address for every database could not say where a database
     * actually is.
     */
    private JsonObject databaseObject(Database database, boolean withPassword) {
        JsonObject host = new JsonObject();
        host.addProperty("address", database.host());
        host.addProperty("port", database.port());
        JsonObject attributes = new JsonObject();
        attributes.addProperty("id", database.id());
        attributes.add("host", host);
        attributes.addProperty("name", database.name());
        attributes.addProperty("username", database.username());
        attributes.addProperty("connections_from", database.remote());
        // Which engine serves it: an operator has to know whether it is a host, a file, or this panel's own.
        attributes.addProperty("engine", database.engineId());
        attributes.addProperty("max_connections", 0);
        JsonObject object = new JsonObject();
        object.addProperty("object", "server_database");
        object.add("attributes", attributes);
        if (withPassword) {
            // Inside attributes, not beside them: the interface's own transformer is handed item.attributes (for
            // the list) or response.data.attributes (for a create) and reads
            // `data.relationships.password.attributes.password` from that - so a top-level `relationships` is
            // invisible to it, and an absent one makes its code throw instead of showing the dialog.
            JsonObject password = new JsonObject();
            password.addProperty("password", database.password());
            JsonObject relationship = new JsonObject();
            relationship.addProperty("object", "database_password");
            relationship.add("attributes", password);
            JsonObject relationships = new JsonObject();
            relationships.add("password", relationship);
            attributes.add("relationships", relationships);
        }
        return object;
    }


    /**
     * The one MySQL connection this core keeps, built the first time it is needed.
     *
     * <p>Lazy on purpose: a panel that cannot provision databases (no host configured) must still start, and a
     * panel whose MySQL is down must still serve everything else. Synchronised because the panel answers on
     * several threads at once and two connections are not better than one.
     *
     * <p>In local mode the connection belongs to {@link LocalMariaDb}, which is the only thing that can open
     * the sealed administrator password, and which throws a connection away and opens another when the server
     * it was talking to has been restarted.
     *
     * <p>An operator's host is kept the same way: a connection cached for the lifetime of the process is a
     * connection that outlives the MySQL server it points at, and a host that is restarted - which happens
     * without anybody asking this core - would break every database operation until somebody thought to
     * restart the panel. A cached connection is therefore pinged, and replaced when the host no longer
     * answers on it.
     */
    private MySqlAdmin mysql() throws IOException {
        LocalMariaDb local = localDatabase;
        if (local != null) {
            return local.admin();
        }
        synchronized (this) {
            if (mysqlHost != null) {
                try {
                    mysqlHost.ping();
                    return mysqlHost;
                } catch (IOException | RuntimeException dead) {
                    // The host was restarted, or the connection to it died. Holding on to it - which this did - 
                    // makes every database operation fail until somebody restarts the whole panel, which is not
                    // something an operator should have to guess. A connection is what is being kept, not the
                    // right to believe in it.
                    mysqlHost = null;
                }
            }
            mysqlHost = MySqlAdmin.overJdbc(config.database());
            return mysqlHost;
        }
    }

    private boolean databasesConfigured() {
        return !availableEngines().isEmpty();
    }

    /**
     * Invitation codes. Registration has always needed one, and until now nothing in this core could mint one:
     * the store had a create method that only tests called. The administration page is where an operator asks
     * for a code, and where the ones already handed out are listed and can be withdrawn.
     */
    private void invitesApi(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        if (!who.isAdmin()) {
            fail(response, 403, "AccessDeniedHttpException", "Only an administrator can hand out invitations.");
            return;
        }
        String method = request.getMethod();
        try {
            if ("GET".equals(method) || "HEAD".equals(method)) {
                JsonArray data = new JsonArray();
                for (InviteStore.Invite invite : invites.all()) {
                    data.add(inviteObject(invite));
                }
                json(response, 200, list("list", data, data.size(), Math.max(1, data.size()), 1));
                return;
            }
            if ("POST".equals(method)) {
                JsonObject body = body(request);
                int uses = Math.max(0, integer(body, "max_uses", 1));
                int days = Math.max(0, integer(body, "expires_in_days", 7));
                InviteStore.Invite created = invites.create(who.userId(), uses,
                        days == 0 ? Duration.ZERO : Duration.ofDays(days), List.of(), Set.of());
                record("user:invite.create", "Handed out an invitation code", who, request, "",
                        Map.of("code", created.code()));
                json(response, 201, inviteObject(created));
                return;
            }
            if ("DELETE".equals(method)) {
                String code = Optional.ofNullable(request.getParameter("code")).orElse("");
                if (code.isBlank()) {
                    fail(response, 422, "ValidationException", "which invitation should be withdrawn?");
                    return;
                }
                // A code that was never handed out, and one that was already withdrawn, are not a successful
                // withdrawal: answering 204 to both tells an operator their click did something it did not.
                InviteStore.Invite existing = invites.all().stream()
                        .filter(candidate -> candidate.code().equals(code))
                        .findFirst().orElse(null);
                if (existing == null) {
                    fail(response, 404, "NotFoundHttpException", "no invitation with the code <" + code
                            + "> was handed out by this core");
                    return;
                }
                if (existing.revoked()) {
                    fail(response, 409, "ConflictHttpException", "the invitation <" + code
                            + "> was already withdrawn");
                    return;
                }
                invites.revoke(code);
                record("user:invite.delete", "Withdrew an invitation code", who, request, "",
                        Map.of("code", code));
                noContent(response);
                return;
            }
            fail(response, 405, "MethodNotAllowedHttpException", "This method is not supported.");
        } catch (IOException e) {
            fail(response, 500, "InternalError", "the invitation could not be stored: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            fail(response, 422, "ValidationException", e.getMessage());
        }
    }

    private JsonObject inviteObject(InviteStore.Invite invite) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("code", invite.code());
        attributes.addProperty("link", "/auth/register?invite=" + invite.code());
        attributes.addProperty("created_at", atomDate(invite.createdAt()));
        attributes.addProperty("expires_at",
                invite.expiresAtMillis() == 0 ? null : atomDate(invite.expiresAtMillis()));
        attributes.addProperty("max_uses", invite.maxUses());
        attributes.addProperty("uses", invite.uses());
        attributes.addProperty("remaining_uses", invite.remainingUses());
        attributes.addProperty("revoked", invite.revoked());
        attributes.addProperty("usable", invite.isUsable(System.currentTimeMillis()));
        JsonObject object = new JsonObject();
        object.addProperty("object", "invite");
        object.add("attributes", attributes);
        return object;
    }

    private JsonObject systemPermissions() {
        JsonObject attributes = new JsonObject();
        attributes.add("permissions", PermissionCatalog.asJson());
        JsonObject object = new JsonObject();
        object.addProperty("object", "system_permissions");
        object.add("attributes", attributes);
        return object;
    }

    /**
     * The command line the interface shows on the console page.
     *
     * <p>Built by the same code that builds the child's argument vector, so what the panel shows is what
     * will run - heap ceiling, processor count and all - and not a reconstruction that quietly leaves them
     * out.
     */
    private String invocationOf(Instance instance) {
        try {
            return String.join(" ", core.commandLine(instance));
        } catch (RuntimeException e) {
            return "java -jar " + instance.jar();
        }
    }

    /**
     * Changes the signed-in person's own password. The first password this panel ever prints is
     * generated, so this is the screen that makes "change it after signing in" possible at all.
     */
    private void changePassword(HttpServletResponse response, PanelTokens.Session who, JsonObject body)
            throws IOException {
        String current = string(body, "current_password", "");
        String password = string(body, "password", "");
        String confirmation = string(body, "password_confirmation", password);
        UserStore.User user = users.byId(who.userId()).orElse(null);
        if (user == null) {
            fail(response, 404, "NotFoundHttpException", "That account does not exist.");
            return;
        }
        if (!users.verify(user, current)) {
            fail(response, 422, "InvalidPasswordException", "The current password is not correct.");
            return;
        }
        if (!password.equals(confirmation)) {
            fail(response, 422, "InvalidRequestException", "The two passwords do not match.");
            return;
        }
        try {
            users.changePassword(user.id(), password);
            activity.record("user:account.password", "Changed their password",
                    new ActivityLog.Actor(user.id(), user.username(), user.email(), "", false), "", Map.of());
            noContent(response);
        } catch (IllegalArgumentException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
        }
    }

    /** Changes the address, only on a panel that uses addresses at all. */
    private void changeEmail(HttpServletResponse response, PanelTokens.Session who, JsonObject body)
            throws IOException {
        if (config.email().isDisabled()) {
            fail(response, 422, "InvalidRequestException",
                    "This panel does not use email addresses; an account is identified by its username.");
            return;
        }
        UserStore.User user = users.byId(who.userId()).orElse(null);
        if (user == null) {
            fail(response, 404, "NotFoundHttpException", "That account does not exist.");
            return;
        }
        if (!users.verify(user, string(body, "password", ""))) {
            fail(response, 422, "InvalidPasswordException", "Your password is not correct.");
            return;
        }
        try {
            users.updateEmail(user.id(), string(body, "email", ""));
            noContent(response);
        } catch (IllegalArgumentException e) {
            fail(response, 422, "InvalidRequestException", e.getMessage());
        }
    }

    /**
     * Starts a two-factor setup: a fresh secret, drawn as a QR code for the app to scan, plus the secret in
     * text for anyone typing it in by hand. Nothing is stored against the account until a code proves the
     * app was actually added - otherwise a mistyped setup would lock the operator out of their own panel.
     */
    private void twoFactorSetup(HttpServletResponse response, PanelTokens.Session who) throws IOException {
        byte[] secret = Totp.randomSecret();
        String encoded = Totp.base32(secret);
        pendingTwoFactor.put(who.userId(), encoded);
        JsonObject data = new JsonObject();
        data.addProperty("image_url_data", QrCodes.pngDataUri(Totp.otpauthUri("HYDRA", who.username(), secret)));
        data.addProperty("secret", encoded);
        JsonObject answer = new JsonObject();
        answer.add("data", data);
        json(response, 200, answer);
    }

    /** Confirms the setup with a code from the app, and hands back the recovery codes exactly once. */
    private void enableTwoFactor(HttpServletResponse response, HttpServletRequest request, PanelTokens.Session who,
                                 JsonObject body) throws IOException {
        UserStore.User user = users.byId(who.userId()).orElse(null);
        if (user == null) {
            fail(response, 404, "NotFoundHttpException", "That account does not exist.");
            return;
        }
        if (!users.verify(user, string(body, "password", ""))) {
            fail(response, 422, "InvalidPasswordException", "Your password is not correct.");
            return;
        }
        String pending = pendingTwoFactor.get(who.userId());
        if (pending == null) {
            fail(response, 422, "TwoFactorAuthFailedException",
                    "This setup has expired; reload the page to see a new code.");
            return;
        }
        String code = string(body, "code", "").trim();
        if (code.isEmpty() || !Totp.verify(Totp.fromBase32(pending), code, System.currentTimeMillis() / 1000L, 1)) {
            fail(response, 422, "TwoFactorAuthFailedException",
                    "That code is not valid. Check the clock on your device and try the next one.");
            return;
        }
        List<String> recovery = RecoveryCodes.generate();
        users.setTwoFactor(user.id(), secretBox.seal(pending),
                recovery.stream().map(RecoveryCodes::hash).toList());
        pendingTwoFactor.remove(who.userId());
        activity.record("user:two-factor.enabled", "Turned on two-factor authentication",
                actorOf(who, request), "", Map.of());
        JsonArray tokens = new JsonArray();
        recovery.forEach(tokens::add);
        JsonObject attributes = new JsonObject();
        attributes.add("tokens", tokens);
        JsonObject answer = new JsonObject();
        answer.add("attributes", attributes);
        json(response, 200, answer);
    }

    /** Turns it off, with the password: losing a phone is not a way to lose an account, and neither is
     * anyone at an unlocked browser. */
    private void disableTwoFactor(HttpServletResponse response, HttpServletRequest request, PanelTokens.Session who,
                                  JsonObject body) throws IOException {
        UserStore.User user = users.byId(who.userId()).orElse(null);
        if (user == null) {
            fail(response, 404, "NotFoundHttpException", "That account does not exist.");
            return;
        }
        if (!users.verify(user, string(body, "password", ""))) {
            fail(response, 422, "InvalidPasswordException", "Your password is not correct.");
            return;
        }
        users.clearTwoFactor(user.id());
        pendingTwoFactor.remove(who.userId());
        activity.record("user:two-factor.disabled", "Turned off two-factor authentication",
                actorOf(who, request), "", Map.of());
        noContent(response);
    }

    private JsonObject account(PanelTokens.Session session) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("id", Math.abs(session.userId().hashCode()));
        attributes.addProperty("admin", session.isAdmin());
        attributes.addProperty("username", session.username());
        attributes.addProperty("email", "");
        attributes.addProperty("first_name", session.username());
        attributes.addProperty("last_name", "");
        attributes.addProperty("language", "en");
        JsonObject object = new JsonObject();
        object.addProperty("object", "user");
        object.add("attributes", attributes);
        return object;
    }

    /**
     * The keys this account has, in the shape the interface's "API Credentials" screen reads. A secret
     * is never part of this answer, and cannot be: only a digest of it exists.
     */
    private void listApiKeys(HttpServletResponse response, PanelTokens.Session who) throws IOException {
        JsonArray data = new JsonArray();
        for (ApiKeys.Key key : apiKeys.list(who.userId())) {
            data.add(apiKeyObject(key));
        }
        JsonObject answer = new JsonObject();
        answer.addProperty("object", "list");
        answer.add("data", data);
        json(response, 200, answer);
    }

    /** Creates a key and answers with its one and only copy of the secret. */
    private void createApiKey(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who)
            throws IOException {
        JsonObject body;
        try {
            body = body(request);
        } catch (RuntimeException e) {
            fail(response, 422, "ValidationException", "The key request could not be read.");
            return;
        }
        String description = body.has("description") && !body.get("description").isJsonNull()
                ? body.get("description").getAsString() : "";
        List<String> allowedIps = new ArrayList<>();
        if (body.has("allowed_ips") && !body.get("allowed_ips").isJsonNull()) {
            if (!body.get("allowed_ips").isJsonArray()) {
                fail(response, 422, "ValidationException", "allowed_ips must be a list of addresses.");
                return;
            }
            for (JsonElement entry : body.getAsJsonArray("allowed_ips")) {
                if (!entry.isJsonNull()) {
                    allowedIps.add(entry.getAsString());
                }
            }
        }
        try {
            ApiKeys.Created created = apiKeys.create(who.userId(), description, allowedIps,
                    System.currentTimeMillis());
            record("user:api-key.create", "Created API key " + created.key().identifier(), who, request, "",
                    Map.of("identifier", created.key().identifier()));
            JsonObject object = apiKeyObject(created.key());
            JsonObject meta = new JsonObject();
            meta.addProperty("secret_token", created.token().substring(created.key().identifier().length()));
            object.add("meta", meta);
            json(response, 200, object);
        } catch (IllegalArgumentException e) {
            fail(response, 422, "ValidationException", e.getMessage());
        } catch (IOException e) {
            fail(response, 500, "InternalError", "the key could not be stored: " + e.getMessage());
        }
    }

    /** Revokes one key; every request using it fails from this point on. */
    private void revokeApiKey(HttpServletRequest request, HttpServletResponse response, PanelTokens.Session who,
                              String identifier) throws IOException {
        try {
            if (!apiKeys.revoke(who.userId(), identifier)) {
                fail(response, 404, "ModelNotFoundException", "No API key with that identifier exists.");
                return;
            }
        } catch (IOException e) {
            fail(response, 500, "InternalError", "the key could not be removed: " + e.getMessage());
            return;
        }
        record("user:api-key.delete", "Revoked API key " + identifier, who, request, "",
                Map.of("identifier", identifier));
        noContent(response);
    }

    private JsonObject apiKeyObject(ApiKeys.Key key) {
        JsonObject attributes = new JsonObject();
        attributes.addProperty("identifier", key.identifier());
        attributes.addProperty("description", key.description());
        JsonArray ips = new JsonArray();
        key.allowedIps().forEach(ips::add);
        attributes.add("allowed_ips", ips);
        attributes.addProperty("last_used_at", key.lastUsedAtMillis() == 0 ? null : atomDate(key.lastUsedAtMillis()));
        attributes.addProperty("created_at", atomDate(key.createdAtMillis()));
        JsonObject object = new JsonObject();
        object.addProperty("object", "api_key");
        object.add("attributes", attributes);
        return object;
    }

    private static String atomDate(long millis) {
        return java.time.Instant.ofEpochMilli(millis).toString();
    }

    private void renderShell(HttpServletRequest request, HttpServletResponse response, String path) throws IOException {
        boolean authArea = path.startsWith("/auth");
        Optional<PanelTokens.Session> session = session(request);
        String userScript = session
                .map(who -> "<script>window.PterodactylUser = " + vueUser(who) + ";</script>")
                .orElse("");
        // Their dialog, their classes: see web/assets/hydra-modals.js. It travels with every page, because the
        // interface is one document and any screen can turn into any other without loading a page: the button
        // it draws belongs to the list of servers, the delete card to a server's settings, the invitation codes
        // to the account section, and the script decides which of them belongs where by looking at the address.
        // Loading it only on the screen a piece started on is what once left the create button floating over
        // every server screen and the invitation codes never drawn at all.
        String modalsScript = "<script defer src=\"/assets/hydra-modals.js?v="
                + assets.versionOf("/assets/hydra-modals.js") + "\"></script>";

        JsonObject site = new JsonObject();
        site.addProperty("name", "HYDRA");
        site.addProperty("locale", "en");
        JsonObject recaptcha = new JsonObject();
        recaptcha.addProperty("enabled", false);
        recaptcha.addProperty("siteKey", "");
        site.add("recaptcha", recaptcha);

        String html = shell
                .replace("{{TITLE}}", "HYDRA")
                .replace("{{CSRF}}", csrfCookieValue(request).orElse(""))
                .replace("{{USER_SCRIPT}}", userScript)
                .replace("{{SITE_CONFIGURATION}}", GSON.toJson(site))
                .replace("{{MAIN_JS}}", assets.scriptTag("main.js"))
                .replace("{{BODY_CLASS}}", authArea ? "bg-neutral-900" : "bg-neutral-800")
                .replace("{{CONTAINER}}", (authArea
                        ? "<div id=\"app\"></div>"
                        : "<div id=\"modal-portal\"></div>\n        <div id=\"app\"></div>")
                        + modalsScript);

        response.setStatus(HttpServletResponse.SC_OK);
        // The shell is the document that names the versioned URL of hydra-modals.js: a browser that kept it would
        // keep loading the previous build's script for the rest of the day, whatever the query on that URL says.
        response.setHeader("Cache-Control", "no-cache");
        response.setContentType("text/html; charset=utf-8");
        response.setCharacterEncoding("UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write(html);
        writer.flush();
    }

    /** The shape the interface's {window.PterodactylUser} expects, field for field. */
    private String vueUser(PanelTokens.Session session) {
        JsonObject user = new JsonObject();
        user.addProperty("uuid", session.userId());
        user.addProperty("username", session.username());
        user.addProperty("email", "");
        user.addProperty("language", "en");
        user.addProperty("root_admin", session.isAdmin());
        user.addProperty("use_totp", false);
        user.addProperty("created_at", "");
        user.addProperty("updated_at", "");
        return GSON.toJson(user);
    }

    /**
     * Who is making this request: a browser session from its cookie, or the account an API key belongs
     * to.
     *
     * <p>The two arrive on the same port and the same paths, and are told apart by the credential
     * itself - a key in {@code Authorization: Bearer …} is not a cookie and a browser never sends one
     * by itself. A key carries exactly the rights of the person who owns it, which is what makes a
     * script able to do everything that person can do and nothing more.
     */
    private Optional<PanelTokens.Session> session(HttpServletRequest request) {
        Optional<ApiKeys.Check> key = presentedKey(request);
        if (key.isPresent()) {
            return keySession(key.orElseThrow());
        }
        return csrfAndSession(request).flatMap(pair -> pair.session());
    }

    /**
     * The API key this request presented, if any. Resolved once per request: an address check and a
     * digest comparison are cheap but pointless to repeat.
     */
    private Optional<ApiKeys.Check> presentedKey(HttpServletRequest request) {
        if (Boolean.TRUE.equals(request.getAttribute(API_KEY_RESOLVED))) {
            Object cached = request.getAttribute(API_KEY_ATTRIBUTE);
            return cached instanceof ApiKeys.Check check ? Optional.of(check) : Optional.empty();
        }
        request.setAttribute(API_KEY_RESOLVED, Boolean.TRUE);
        String header = request.getHeader("Authorization");
        if (header == null || header.length() < 8 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        Optional<ApiKeys.Check> check = apiKeys.verify(header.substring(7).trim(), ipOf(request),
                System.currentTimeMillis());
        check.ifPresent(value -> request.setAttribute(API_KEY_ATTRIBUTE, value));
        return check;
    }

    /** The person a key belongs to, as a session that lasts as long as the key does. */
    private Optional<PanelTokens.Session> keySession(ApiKeys.Check check) {
        if (!check.addressAllowed()) {
            return Optional.empty();
        }
        return users.byId(check.key().userId())
                .map(owner -> new PanelTokens.Session(owner.id(), owner.username(), owner.role(), Long.MAX_VALUE));
    }

    /** True for the endpoints where a key must not be accepted, whatever it was created with. */
    private static boolean isCredentialPath(String path) {
        return path.equals("/api/client/account/password")
                || path.equals("/api/client/account/email")
                || path.startsWith("/api/client/account/two-factor")
                || path.equals("/api/client/account/api-keys")
                || path.startsWith("/api/client/account/api-keys/");
    }

    private Optional<SessionCookies> csrfAndSession(HttpServletRequest request) {
        String token = null;
        String csrf = null;
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (SESSION_COOKIE.equals(cookie.getName())) {
                    token = cookie.getValue();
                } else if (CSRF_COOKIE.equals(cookie.getName())) {
                    csrf = cookie.getValue();
                }
            }
        }
        Optional<PanelTokens.Session> session = token == null
                ? Optional.empty()
                : tokens.verify(token, System.currentTimeMillis());
        return Optional.of(new SessionCookies(session, csrf));
    }

    private record SessionCookies(Optional<PanelTokens.Session> session, String csrf) {
    }

    private Optional<String> csrfCookieValue(HttpServletRequest request) {
        return csrfAndSession(request).map(SessionCookies::csrf);
    }

    private boolean csrfMatches(HttpServletRequest request) {
        String header = request.getHeader(CSRF_HEADER);
        return csrfCookieValue(request)
                .filter(cookie -> header != null && !cookie.isEmpty() && cookie.equals(header))
                .isPresent();
    }

    private static String newCsrfToken() {
        return java.util.UUID.randomUUID().toString().replace("-", "")
                + java.util.UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * The body of a request as text.
     *
     * <p>Read as bytes and decoded here rather than through the servlet's reader: that reader falls back to
     * ISO-8859-1 for a media type without a charset, and the interface sends every body - JSON and the editor's
     * plain text alike - as UTF-8. That fallback is what turned Russian text typed in the editor into
     * double-encoded mojibake when it was written back as UTF-8. A Content-Type that names a charset is still
     * honoured, and bytes that are not text in the resulting character set are refused rather than replaced.
     */
    private String readBody(HttpServletRequest request) throws IOException {
        byte[] raw = request.getInputStream().readAllBytes();
        Charset charset = requestCharset(request);
        try {
            return charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("the request body is not valid " + charset.name(), e);
        }
    }

    private static Charset requestCharset(HttpServletRequest request) throws IOException {
        String declared = request.getCharacterEncoding();
        if (declared == null || declared.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(declared);
        } catch (IllegalArgumentException e) {
            throw new IOException("the request declares an unknown character set: " + declared, e);
        }
    }

    private void json(HttpServletResponse response, int status, JsonObject body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json; charset=utf-8");
        response.setCharacterEncoding("UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write(GSON.toJson(body));
        writer.flush();
    }

    /** The error shape the interface parses: {@code errors[0].detail} becomes the message shown. */
    private void fail(HttpServletResponse response, int status, String code, String detail) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("status", String.valueOf(status));
        error.addProperty("detail", detail);
        JsonArray errors = new JsonArray();
        errors.add(error);
        JsonObject body = new JsonObject();
        body.add("errors", errors);
        try {
            json(response, status, body);
        } catch (IOException e) {
            response.setStatus(status);
        }
    }

    /** Kept for later screens: the console buffer of one server, for the log view. */
    ConsoleBuffer consoleOf(String instanceId) {
        return core.runtime(instanceId).map(ServerRuntime::console).orElse(null);
    }

    /**
     * A request budget per key: a sliding window, because a script that is stuck in a loop should be
     * told to wait rather than allowed to spend the whole panel's attention on itself.
     */
    static final class ApiRateLimiter {

        private final int limit;
        private final Duration window;
        private final Map<String, java.util.ArrayDeque<Long>> hits = new java.util.concurrent.ConcurrentHashMap<>();

        ApiRateLimiter(int limit, Duration window) {
            this.limit = limit;
            this.window = window;
        }

        boolean allow(String identifier, long nowMillis) {
            if (hits.size() > 1_000) {
                hits.values().removeIf(seconds -> {
                    synchronized (seconds) {
                        return seconds.isEmpty()
                                || seconds.peekLast() < nowMillis - window.toMillis();
                    }
                });
            }
            java.util.ArrayDeque<Long> recent = hits.computeIfAbsent(identifier,
                    key -> new java.util.ArrayDeque<>());
            synchronized (recent) {
                long cutoff = nowMillis - window.toMillis();
                while (!recent.isEmpty() && recent.peekFirst() < cutoff) {
                    recent.pollFirst();
                }
                if (recent.size() >= limit) {
                    return false;
                }
                recent.addLast(nowMillis);
                return true;
            }
        }
    }
}