package net.hydra.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Turns a directory into a Minecraft server the core can start.
 *
 * <p>Deliberately narrow: the core owns the port, the bind address and the EULA, and leaves
 * everything else alone. The operator's {@code server.properties} is edited in place rather
 * than replaced, so tuning done through the panel's file manager survives.
 *
 * <p>The bind address is a security decision, not a cosmetic one. The hosting panel forwards
 * only the ports it allocated to us, and a backend that listened on every interface could be
 * reached directly on such a port, skipping the proxy and the authentication the proxy is
 * going to provide.
 *
 * <p>The EULA is accepted here because the panel asks the operator before a server is created;
 * a server that cannot legally start is not a server the core can run.
 */
public final class ChildServerFiles {

    private static final String SERVER_PROPERTIES = "server.properties";
    private static final String EULA = "eula.txt";

    /** RCON sits a thousand ports from the game port, on loopback, so nothing has to be allocated for it. */
    static int rconPortFor(int gamePort) {
        return gamePort <= 64535 ? gamePort + 1000 : gamePort - 1000;
    }

    /** Twenty-four hex characters: long enough that guessing it is not a thing. */
    static String randomPassword() {
        byte[] random = new byte[12];
        new java.security.SecureRandom().nextBytes(random);
        return java.util.HexFormat.of().formatHex(random);
    }

    private ChildServerFiles() {
    }

    /**
     * Brings a server directory in line with its configuration: the port it must listen on and,
     * for a proxied backend, the fact that it may only be reached through the proxy. Called when
     * a server is created and whenever its settings change.
     */
    public static void apply(Path instanceDirectory, Instance instance) throws IOException {
        Files.createDirectories(instanceDirectory);

        Path propertiesFile = instanceDirectory.resolve(SERVER_PROPERTIES);
        ServerProperties properties = ServerProperties.read(propertiesFile);
        properties.set("server-ip", instance.bind().address());
        properties.set("server-port", String.valueOf(instance.port()));
        properties.set("query.port", String.valueOf(instance.port()));
        if (instance.role() != Instance.Role.PROXY && properties.get("enable-rcon").isEmpty()) {
            // RCON is how the core can ask who is playing: the one question standard input cannot answer.
            // It listens on the address the server itself binds, so a proxied backend keeps it on loopback;
            // a server that is reachable directly is reachable on this port too, and what protects it is the
            // password generated here, once - a new one on every start would break whatever the operator
            // configured around it.
            properties.set("enable-rcon", "true");
            properties.set("rcon.port", String.valueOf(rconPortFor(instance.port())));
            properties.set("rcon.password", randomPassword());
            properties.set("broadcast-rcon-to-ops", "false");
        }
        properties.write(propertiesFile);

        Path eulaFile = instanceDirectory.resolve(EULA);
        ServerProperties eula = ServerProperties.read(eulaFile);
        eula.set("eula", "true");
        eula.write(eulaFile);
    }
}
