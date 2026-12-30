package net.hydra.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;

/**
 * The network: one public port, several servers behind it.
 *
 * <p>The host gives the container one game port, and a backend that bound it would be the only
 * server anyone could reach. So the public port belongs to a proxy, the backends listen on loopback,
 * and this class writes the two files that make that true - Velocity's own configuration and the
 * Paper setting that tells a backend to trust the proxy telling it who a player is.
 *
 * <p>Written from the current state of the core each time a proxy starts, because a stale proxy
 * configuration is a server that exists and cannot be reached.
 */
public final class ProxyNetwork {

    private static final String VELOCITY_CONFIG = "velocity.toml";
    private static final String BUNGEE_CONFIG = "config.yml";
    private static final String FORWARDING_SECRET = "forwarding.secret";
    private static final String PAPER_GLOBAL = Path.of("config", "paper-global.yml").toString();

    private static final SecureRandom RANDOM = new SecureRandom();

    private ProxyNetwork() {
    }

    /**
     * Writes the proxy's configuration: where it listens, which servers it fronts, and which of them
     * to try first.
     *
     * @param proxy    the proxy instance, whose port is the public one
     * @param backends every backend server the proxy should know about
     */
    public static void configureProxy(Path proxyDirectory, Instance proxy, List<Instance> backends)
            throws IOException {
        Files.createDirectories(proxyDirectory);
        if ("bungeecord".equalsIgnoreCase(proxy.software())) {
            configureBungeeCord(proxyDirectory, proxy, backends);
            return;
        }
        forwardingSecret(proxyDirectory);

        StringBuilder servers = new StringBuilder();
        for (Instance backend : backends) {
            servers.append(backend.id().toLowerCase(Locale.ROOT)).append(" = \"")
                    .append(backend.bind().address()).append(':').append(backend.port()).append("\"\n");
        }

        // Velocity refuses to start if any fallback is missing from [servers].
        String fallback = backends.isEmpty() ? "[]" : "[\"" + backends.get(0).id().toLowerCase(Locale.ROOT) + "\"]";
        String motd = backends.size() == 1 ? "HYDRA - 1 server" : "HYDRA - " + backends.size() + " servers";
        String config = """
                # Written by HYDRA Core from the servers it runs. A stale copy of this file is a
                # server nobody can reach, so it is rewritten whenever the proxy starts.
                config-version = "2.0"
                bind = "%s:%d"
                motd = "%s"
                show-max-players = 500
                online-mode = true
                player-info-forwarding-mode = "modern"
                forwarding-secret-file = "%s"
                announce-forge = false
                kick-existing-players = false
                ping-passthrough = "DISABLED"

                [servers]
                %s
                try = %s

                [forced-hosts]

                [advanced]
                compression-threshold = 256
                compression-level = -1
                login-ratelimit = 3000
                connection-timeout = 5000
                read-timeout = 30000
                """.formatted(proxy.bind().address(), proxy.port(), motd, FORWARDING_SECRET,
                servers.toString().stripTrailing(), fallback);
        Files.writeString(proxyDirectory.resolve(VELOCITY_CONFIG), config, StandardCharsets.UTF_8);
    }

    /**
     * BungeeCord's own {@code config.yml}, written from the same list of servers and for the same reason:
     * a proxy configured against yesterday's list is a server nobody can reach.
     */
    static void configureBungeeCord(Path proxyDirectory, Instance proxy, List<Instance> backends)
            throws IOException {
        StringBuilder servers = new StringBuilder();
        for (Instance backend : backends) {
            servers.append("  ").append(backend.id().toLowerCase(Locale.ROOT)).append(":\n")
                    .append("    address: ").append(backend.bind().address()).append(':')
                    .append(backend.port()).append('\n')
                    .append("    restricted: false\n");
        }
        String first = backends.isEmpty() ? "lobby" : backends.get(0).id().toLowerCase(Locale.ROOT);
        String config = """
                # Written by HYDRA Core from the servers it runs. A stale copy of this file is a
                # server nobody can reach, so it is rewritten whenever the proxy starts.
                listeners:
                - host: %s:%d
                  motd: 'HYDRA'
                  max_players: 500
                  query_enabled: false
                  ping_passthrough: false
                  priorities: [%s]
                  bind_local_address: true
                  tab_list: GLOBAL_PING
                  tab_size: 60
                  online_mode: true
                  proxy_protocol: false
                servers:
                %s
                ip_forward: true
                online_mode: true
                network_compression_threshold: 256
                connection_throttle: 3000
                """.formatted(proxy.bind().address(), proxy.port(), first, servers.toString().stripTrailing());
        Files.writeString(proxyDirectory.resolve(BUNGEE_CONFIG), config, StandardCharsets.UTF_8);
    }

    /**
     * Tells a backend to accept players from the proxy.
     *
     * <p>Only written when the file does not exist: once Paper has generated its own configuration,
     * the operator's copy wins. Overwriting a file someone has tuned is worse than leaving it alone.
     */
    public static void configureBackend(Path serverDirectory, String secret) throws IOException {
        configureBackend(serverDirectory, secret, false);
    }

    /** The same, for a backend behind BungeeCord, which forwards identity through spigot.yml. */
    public static void configureBackend(Path serverDirectory, String secret, boolean bungeeCord) throws IOException {
        if (bungeeCord) {
            Path spigot = serverDirectory.resolve("spigot.yml");
            if (Files.exists(spigot)) {
                return;
            }
            String block = """
                    # Written by HYDRA Core: this server is reached through BungeeCord, which forwards
                    # the player's identity. Everything else is Spigot's own default.
                    settings:
                      bungeecord: true
                    """;
            Files.writeString(spigot, block, StandardCharsets.UTF_8);
            return;
        }
        Path file = serverDirectory.resolve(PAPER_GLOBAL);
        if (Files.exists(file)) {
            return;
        }
        Files.createDirectories(file.getParent());
        String block = """
                # Written by HYDRA Core: this server is reached through the proxy, which is what
                # carries the public port. Paper fills in everything else from its own defaults.
                proxies:
                  velocity:
                    enabled: true
                    online-mode: true
                    secret: '%s'
                """.formatted(secret);
        Files.writeString(file, block, StandardCharsets.UTF_8);
    }

    /** The shared secret between the proxy and its backends, created once and then reused. */
    public static String forwardingSecret(Path proxyDirectory) throws IOException {
        Path file = proxyDirectory.resolve(FORWARDING_SECRET);
        if (Files.isRegularFile(file)) {
            String existing = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (!existing.isEmpty()) {
                return existing;
            }
        }
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        StringBuilder secret = new StringBuilder();
        for (byte b : bytes) {
            secret.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        Files.createDirectories(proxyDirectory);
        Files.writeString(file, secret.toString(), StandardCharsets.UTF_8);
        return secret.toString();
    }

    /**
     * The secret a backend already trusts, or an empty string when this server has never been told
     * about a proxy. Read back so a backend is written with the same secret the proxy uses.
     */
    public static String existingSecret(Path serverDirectory) {
        Path file = serverDirectory.resolve(PAPER_GLOBAL);
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.startsWith("secret:")) {
                    return trimmed.substring("secret:".length()).trim().replace("'", "").replace("\"", "");
                }
            }
        } catch (IOException e) {
            return "";
        }
        return "";
    }
}