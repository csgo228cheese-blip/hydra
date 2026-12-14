package net.hydra.core;

/**
 * The state of one server, as the panel names it.
 *
 * <p>{@link #wire()} is the string Pterodactyl expects; keeping the enum and the wire format
 * in one place is what stops the two from drifting into "the panel shows a server as offline
 * while it is running".
 *
 * <p>{@code RUNNING} means the server process is alive - deliberately not "a log line said
 * it finished loading". That is also how the hosting panel judges the container we live in,
 * so a server that is alive but stuck still reads as running, which is the truth.
 */
public enum ServerState {
    OFFLINE("offline"),
    STARTING("starting"),
    RUNNING("running"),
    STOPPING("stopping");

    private final String wire;

    ServerState(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public boolean isRunning() {
        return this == RUNNING || this == STARTING;
    }

    /** Parses a wire value, or null when it is not one we produce. */
    public static ServerState fromWire(String value) {
        for (ServerState state : values()) {
            if (state.wire.equals(value)) {
                return state;
            }
        }
        return null;
    }
}
