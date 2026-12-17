package net.hydra.panel;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.hydra.core.ConsoleBuffer;
import net.hydra.core.Core;
import net.hydra.core.CoreException;
import net.hydra.core.Instance;
import net.hydra.core.ServerRuntime;
import net.hydra.core.ServerState;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketClose;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketError;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketMessage;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketOpen;
import org.eclipse.jetty.websocket.api.annotations.WebSocket;

/**
 * The console, over the websocket protocol the panel's interface already speaks.
 *
 * <p>The first frame must be {@code auth} with a token; until it is verified the connection can do
 * nothing at all. The token names one server and one permission set, so a connection is bound to a
 * server by its credential rather than by its URL - guessing another server's address gets you
 * nowhere.
 *
 * <p>The token has a lifetime, and the interface is built for that: it renews the token and
 * authenticates again on the socket it already holds when the daemon says the token is running out.
 * This socket therefore speaks that part of the protocol too - {@code token expiring} before the
 * expiry, {@code token expired} after it, and a second {@code auth} accepted on a live connection - 
 * because a socket that simply went quiet at the end of the first token left an open tab on the
 * console spinner until somebody reloaded the page.
 *
 * <p>Frames are the panel's: {@code auth success}, {@code status}, {@code console output}, and
 * {@code send command} / {@code send logs} / {@code send stats} coming back. Reusing the vocabulary
 * is what lets the original interface's console work unchanged.
 */
@WebSocket
public final class ConsoleSocket {

    private static final Gson GSON = new Gson();
    private static final int CONSOLE_HISTORY = 200;
    private static final int SUBSCRIBER_QUEUE = 1024;
    private static final long STATS_INTERVAL_MILLIS = 2_000L;
    private static final long POLL_TIMEOUT_MILLIS = 250L;

    /**
     * How long before its expiry a token is announced as expiring, and the shortest gap between two
     * announcements. Wings ticks every thirty seconds and warns inside the last sixty, and the interface
     * answers either announcement the same way: it asks the panel for a fresh token and authenticates
     * again on this socket.
     */
    private static final long EXPIRY_WARNING_MILLIS = 60_000L;
    private static final long EXPIRY_NOTICE_GAP_MILLIS = 30_000L;

    /**
     * The shortest gap between two {@code token expired} answers to work that was refused for it. Told
     * once rather than once per console line, so a busy server cannot turn an expired token into a
     * flood of frames.
     */
    private static final long EXPIRED_ANSWER_GAP_MILLIS = 5_000L;

    /** How often a failure in the console loop is reported, so a broken line cannot spam the core's log. */
    private static final long FAILURE_REPORT_GAP_MILLIS = 60_000L;

    /**
     * How long a power action may take to ask a server to stop before anything is forced. The same window the
     * core itself uses, so the panel and its REST API cannot disagree about how patient a stop is.
     */
    private static final Duration POWER_GRACE = Core.DEFAULT_STOP_GRACE;

    private final Core core;
    private final byte[] secret;

    private volatile Session session;
    private volatile String instanceId;
    private volatile JsonObject claims;
    private volatile boolean mayWrite;
    private volatile boolean closed;
    private volatile ConsoleBuffer.Subscription subscription;
    private Thread pump;
    private volatile long lastStatsAt;
    /** When the token this connection is authenticated with stops working; zero before authentication. */
    private volatile long expiresAtMillis;
    private final AtomicLong lastExpiringNoticeAt = new AtomicLong();
    private final AtomicLong lastExpiredNoticeAt = new AtomicLong();
    private final AtomicLong lastFailureReportAt = new AtomicLong();
    /** One power action at a time, the way Wings guards its own: mashing the buttons starts nothing twice. */
    private final AtomicBoolean powerAction = new AtomicBoolean(false);

    public ConsoleSocket(Core core, byte[] secret) {
        this.core = core;
        this.secret = secret.clone();
    }

    @OnWebSocketOpen
    public void onOpen(Session session) {
        this.session = session;
        session.setMaxTextMessageSize(64 * 1024);
    }

    @OnWebSocketMessage
    public void onMessage(String raw) {
        String event;
        JsonArray args;
        try {
            JsonObject frame = JsonParser.parseString(raw).getAsJsonObject();
            JsonElement name = frame.get("event");
            if (name == null) {
                return;
            }
            event = name.getAsString();
            args = frame.has("args") && frame.get("args").isJsonArray() ? frame.getAsJsonArray("args") : new JsonArray();
        } catch (RuntimeException e) {
            sendRaw(event("daemon error", "the message could not be read"));
            return;
        }

        switch (event) {
            case "auth" -> auth(first(args));
            case "send command" -> command(first(args));
            case "send logs" -> bound().ifPresent(this::sendHistory);
            case "send stats" -> bound().ifPresent(this::sendStats);
            // The interface's power buttons speak this, not a REST route: PowerButtons.tsx sends
            // `set state` with start/stop/restart/kill over this same socket.
            case "set state" -> setState(first(args));
            default -> sendRaw(event("daemon error", "unsupported event <" + event + ">"));
        }
    }

    @OnWebSocketClose
    public void onClose(int statusCode, String reason) {
        stop();
    }

    @OnWebSocketError
    public void onError(Throwable cause) {
        stop();
    }

    /**
     * Authenticates this connection, or renews the token it is already authenticated with.
     *
     * <p>A renewal is not an error path, it is the normal life of a console: the interface holds a token for a
     * few minutes, replaces it when told, and sends it again over the socket it already has. What must not
     * happen is what used to: a token that had merely run out was answered with the invalid-credentials frame
     * and a clean close, and a clean close is the one close the interface does not reconnect after. The tab
     * stayed on the console spinner for the rest of the day.
     */
    private void auth(String token) {
        long now = System.currentTimeMillis();
        Optional<JsonObject> verified = Jwt.verify(secret, token, now);
        if (verified.isEmpty()) {
            Optional<JsonObject> signed = Jwt.signedClaims(secret, token);
            if (signed.isPresent() && Jwt.expired(signed.orElseThrow(), now)) {
                // Ours, and merely out of date: this is exactly what the interface answers by asking for a
                // new token. The socket stays open and nothing else about it changes. An explicit attempt is
                // always answered, not throttled like the refusal of a console line.
                lastExpiredNoticeAt.set(now);
                sendRaw(event("token expired"));
                return;
            }
            sendRaw(event("jwt error", "the console token is not valid"));
            return;
        }
        JsonObject claims = verified.orElseThrow();
        String requested = claims.has("server_uuid") ? claims.get("server_uuid").getAsString() : "";
        if (instanceId != null && !instanceId.equals(requested)) {
            sendRaw(event("jwt error", "this connection is bound to another server"));
            return;
        }
        try {
            // The runtime is created here - not runtime(id), which answers only for a server that already has
            // one. A server that exists but has not been started (which is every server right after the core
            // restarts) was refused here, and with the socket refused the interface never receives an
            // instance: its power buttons are inert and its console stays on "we're having trouble connecting"
            // until somebody starts the server by another route. Created here, not started.
            core.runtimeFor(requested);
        } catch (CoreException e) {
            sendRaw(event("jwt error", "the server is not known to this core"));
            return;
        }
        boolean first = instanceId == null;
        this.instanceId = requested;
        this.claims = claims;
        this.mayWrite = hasPermission(claims, "control.console");
        this.expiresAtMillis = claims.get("exp").getAsLong() * 1000L;
        this.lastExpiringNoticeAt.set(0L);
        this.lastExpiredNoticeAt.set(0L);
        sendRaw(event("auth success"));
        // The history is not pushed from here: the interface clears its terminal and asks for the log the
        // moment it connects, so a tail sent as well would arrive a second time and every old line of the
        // console would be read twice. Wings answers that request and pushes nothing; so does this.
        if (first) {
            startPump();
        }
    }

    private static boolean hasPermission(JsonObject claims, String permission) {
        if (claims.has("is_admin") && claims.get("is_admin").getAsBoolean()) {
            return true;
        }
        JsonElement permissions = claims.get("permissions");
        if (permissions == null || !permissions.isJsonArray()) {
            return false;
        }
        for (JsonElement element : permissions.getAsJsonArray()) {
            if (permission.equals(element.getAsString())) {
                return true;
            }
        }
        return false;
    }

    private void command(String line) {
        Optional<ServerRuntime> runtime = bound();
        if (runtime.isEmpty() || line == null || line.isBlank()) {
            return;
        }
        if (tokenHasRunOut()) {
            sendExpiredNow();
            return;
        }
        if (!mayWrite) {
            sendRaw(event("daemon message", "You do not have permission to send commands to this server."));
            return;
        }
        try {
            runtime.orElseThrow().command(line);
        } catch (Exception e) {
            sendRaw(event("daemon message", "the command could not be delivered: " + e.getMessage()));
        }
    }

    private Optional<ServerRuntime> bound() {
        return instanceId == null ? Optional.empty() : core.runtime(instanceId);
    }

    /**
     * The interface's power buttons, on this same socket.
     *
     * <p>{@code PowerButtons.tsx} sends {@code set state} with {@code start}, {@code stop},
     * {@code restart} or {@code kill} here rather than to a REST route, so leaving this event unanswered - 
     * which this core did - left every power button dead while the console's own commands kept working,
     * because those arrive as {@code send command}. Each action is checked against the permission the
     * interface gates its button on, because a disabled button is not a security boundary.
     *
     * <p>The work runs on its own thread: a stop may take half a minute, and the socket has to stay able to
     * answer {@code send logs} while it does. One exclusive action at a time, as Wings does it, so a mashed
     * button cannot start a server twice; {@code kill} deliberately passes the lock, because forcing a stuck
     * server is exactly when the lock must not stand in the way.
     */
    private void setState(String action) {
        if (instanceId == null || action == null || action.isBlank()) {
            return;
        }
        if (tokenHasRunOut()) {
            sendExpiredNow();
            return;
        }
        String permission = switch (action) {
            case "start" -> "control.start";
            case "restart" -> "control.restart";
            case "stop", "kill" -> "control.stop";
            default -> null;
        };
        if (permission == null) {
            sendRaw(event("daemon error", "unsupported power action <" + action + ">"));
            return;
        }
        if (!hasPermission(claims, permission)) {
            sendRaw(event("daemon message", "You do not have permission to " + action + " this server."));
            return;
        }
        boolean exclusive = !"kill".equals(action);
        if (exclusive && !powerAction.compareAndSet(false, true)) {
            sendRaw(event("daemon error",
                    "another power action is currently being processed for this server, please try again later"));
            return;
        }
        String id = instanceId;
        Thread worker = new Thread(() -> {
            try {
                switch (action) {
                    case "start" -> core.start(id);
                    case "stop" -> core.stop(id, POWER_GRACE);
                    case "restart" -> {
                        core.stop(id, POWER_GRACE);
                        core.start(id);
                    }
                    case "kill" -> core.kill(id);
                    default -> {
                    }
                }
            } catch (CoreException e) {
                send(event("daemon error", e.getMessage()));
            } finally {
                if (exclusive) {
                    powerAction.set(false);
                }
            }
        }, "hydra-power-" + id + "-" + action);
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Reads the runtime's console, pushes its numbers, and keeps up with that runtime being replaced.
     *
     * <p>A runtime object does not live as long as the server it runs: changing a setting - the Java version,
     * the memory, the jar - makes the core build a new one at the next start, and a socket subscribed to the
     * old one goes deaf. Its console stops printing and its power buttons keep whatever state they last
     * heard, so an operator whose server is actually running sees a dead Stop button. This follows the swap
     * instead of holding the object it authenticated with.
     *
     * <p>The numbers go out every couple of seconds without being asked. The interface asks once, when its
     * socket object is created, and never again - so after any reconnection a socket that only answered that
     * one request pushed nothing, the statistics panel froze at its last values, and the connection then sat
     * idle until something closed it. Wings pushes resource usage on its own for the same reason: an open
     * console is a live connection, not a request that was answered.
     */
    private void startPump() {
        Thread worker = new Thread(() -> {
            ServerRuntime subscribed = null;
            while (!closed) {
                try {
                    ServerRuntime current = bound().orElse(null);
                    if (current != null && current != subscribed) {
                        subscribe(current);
                        subscribed = current;
                        sendStatus(current.state());
                    }
                    announceTokenLife();
                    String line = subscription == null ? null : subscription.poll(POLL_TIMEOUT_MILLIS);
                    if (line != null) {
                        sendConsole(List.of(line));
                        continue;
                    }
                    if (current != null && System.currentTimeMillis() - lastStatsAt >= STATS_INTERVAL_MILLIS) {
                        sendStats(current);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    // A console that goes silent because one line could not be read is a console an operator
                    // reads as broken. Say it happened, wait a moment, and keep following the server.
                    reportFailure(e);
                    sleep(POLL_TIMEOUT_MILLIS);
                }
            }
        }, "hydra-console-" + instanceId);
        worker.setDaemon(true);
        this.pump = worker;
        worker.start();
    }

    /**
     * Tells the client when the token it authenticated with is about to end, and again when it has.
     *
     * <p>Both announcements mean the same thing to the interface: ask the panel for a new token and send it on
     * this socket. Without them a console simply stops being allowed to work at the end of the first token,
     * which is the state an operator finds an open tab in the morning.
     */
    private void announceTokenLife() {
        long expires = expiresAtMillis;
        if (expires <= 0) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now >= expires) {
            sendTokenExpired(EXPIRY_NOTICE_GAP_MILLIS);
        } else if (expires - now <= EXPIRY_WARNING_MILLIS) {
            announce(lastExpiringNoticeAt, now, EXPIRY_NOTICE_GAP_MILLIS, "token expiring");
        }
    }

    /** The first {@code token expired} answer to work that was refused, at most once per notice gap. */
    private void sendExpiredNow() {
        sendTokenExpired(EXPIRED_ANSWER_GAP_MILLIS);
    }

    private void sendTokenExpired(long gapMillis) {
        announce(lastExpiredNoticeAt, System.currentTimeMillis(), gapMillis, "token expired");
    }

    private void announce(AtomicLong lastAt, long now, long gapMillis, String event) {
        long previous = lastAt.get();
        if (now - previous >= gapMillis && lastAt.compareAndSet(previous, now)) {
            sendRaw(event(event));
        }
    }

    /** Points this socket at a runtime's console, dropping an earlier subscription if there was one. */
    private void subscribe(ServerRuntime runtime) {
        ConsoleBuffer.Subscription previous = subscription;
        if (previous != null) {
            previous.close();
        }
        subscription = runtime.console().subscribe(SUBSCRIBER_QUEUE);
        runtime.addStateListener(this::sendStatus);
    }

    private void sendStatus(ServerState state) {
        if (instanceId == null) {
            return;
        }
        // Read from the runtime that is current now, not from the one that fired: after a swap the old object
        // can still announce the state it was left in, and pushing that would put the stale state back.
        core.runtime(instanceId).ifPresent(runtime -> send(event("status", runtime.state().wire())));
    }

    private void sendStats(ServerRuntime runtime) {
        lastStatsAt = System.currentTimeMillis();
        Instance instance = runtime.instance();
        // A JSON *string*: the interface runs JSON.parse on this argument, so an object here is an object
        // it throws on, and every number on the console page stays at zero.
        send(event("stats", GSON.toJson(ServerStats.wireStats(core, instance, core.diskBytes(instance.id())))));
    }

    /**
     * One line per frame, each as the argument itself.
     *
     * <p>Not a list: the interface's console writes {@code args[0]} with {@code writeln}, so an array of
     * lines is an array it calls {@code .replace} on - which throws, and leaves the console empty while the
     * server is running and talking. The whole backlog therefore goes out as several frames.
     */
    private void sendConsole(List<String> lines) {
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            send(event("console output", line));
        }
    }

    /**
     * The tail of the log, answering the interface's own request for it.
     *
     * <p>Wings answers this only while the server is running. A stopped server answers with its last lines
     * here, because reading why a server stopped is the first thing an operator wants and the alternative is a
     * console that looks broken. A server that has never been started has no log at all, and one true line
     * beats the spinner the interface shows until something arrives.
     */
    private void sendHistory(ServerRuntime runtime) {
        List<String> history = runtime.console().tail(CONSOLE_HISTORY);
        if (history.isEmpty()) {
            if (!runtime.state().isRunning()) {
                sendConsole(List.of("[hydra] this server has not been started yet"));
            }
            return;
        }
        sendConsole(history);
    }

    /** True once the token this socket is authenticated with has run out. */
    private boolean tokenHasRunOut() {
        long expires = expiresAtMillis;
        return expires > 0 && System.currentTimeMillis() >= expires;
    }

    /** The first sign that something in the console loop failed, at most once per report gap. */
    private void reportFailure(RuntimeException cause) {
        long now = System.currentTimeMillis();
        long previous = lastFailureReportAt.get();
        if (now - previous < FAILURE_REPORT_GAP_MILLIS || !lastFailureReportAt.compareAndSet(previous, now)) {
            return;
        }
        System.out.println("[hydra] the console of " + instanceId + " hit an error and kept following the"
                + " server: " + cause);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static JsonObject event(String name, String... args) {
        JsonObject frame = new JsonObject();
        frame.addProperty("event", name);
        if (args.length > 0) {
            JsonArray values = new JsonArray();
            for (String arg : args) {
                values.add(arg);
            }
            frame.add("args", values);
        }
        return frame;
    }

    private static String first(JsonArray args) {
        return args.isEmpty() || args.get(0).isJsonNull() ? null : args.get(0).getAsString();
    }

    /**
     * A frame about the server: nothing of it leaves once the token has run out.
     *
     * <p>The token's lifetime is a promise to the operator who signed in that this socket stops being a way
     * into the console when it ends, and the interface replaces the token long before that happens. What
     * arrives after the expiry is answered with {@code token expired}, which is the request to replace it.
     */
    private void send(JsonObject frame) {
        if (tokenHasRunOut()) {
            sendExpiredNow();
            return;
        }
        sendRaw(frame);
    }

    /** A frame about the connection itself, which is never subject to the token that is the subject. */
    private void sendRaw(JsonObject frame) {
        Session current = session;
        if (current == null || closed || !current.isOpen()) {
            return;
        }
        try {
            current.sendText(GSON.toJson(frame), Callback.NOOP);
        } catch (RuntimeException e) {
            // A socket that died mid-send is not worth reporting; the close handler cleans up.
            stop();
        }
    }

    private void stop() {
        closed = true;
        ConsoleBuffer.Subscription current = subscription;
        if (current != null) {
            current.close();
            subscription = null;
        }
        Thread worker = pump;
        if (worker != null) {
            worker.interrupt();
            pump = null;
        }
    }
}