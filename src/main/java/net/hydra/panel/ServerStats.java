package net.hydra.panel;

import com.google.gson.JsonObject;
import net.hydra.core.Core;
import net.hydra.core.Instance;
import net.hydra.core.ProcessMetrics;
import net.hydra.core.ServerRuntime;

/**
 * The live numbers the interface draws.
 *
 * <p>One place decides what "memory usage" and "uptime" mean, so the REST endpoint and the console
 * websocket can never disagree about the same server. Network counters read zero until the proxy
 * slice exists: reporting a number we do not measure would be worse than reporting nothing.
 */
final class ServerStats {

    private ServerStats() {
    }

    /** The resource object, in the exact shape the interface's own transformer reads. */
    static JsonObject resources(Core core, Instance instance, long diskBytes) {
        ServerRuntime runtime = core.runtime(instance.id()).orElse(null);
        long memoryBytes = 0L;
        double cpuAbsolute = 0.0;
        long uptime = uptimeMillis(runtime);
        if (runtime != null && runtime.pid() > 0 && runtime.state().isRunning()) {
            ProcessMetrics.Sample sample = ProcessMetrics.read(runtime.pid(), instance.memoryMb(), instance.cpus(),
                    uptime);
            memoryBytes = sample.memoryBytes();
            cpuAbsolute = sample.cpuAbsolute();
        }
        JsonObject numbers = new JsonObject();
        numbers.addProperty("memory_bytes", memoryBytes);
        numbers.addProperty("cpu_absolute", cpuAbsolute);
        numbers.addProperty("disk_bytes", diskBytes);
        numbers.addProperty("network_rx_bytes", 0L);
        numbers.addProperty("network_tx_bytes", 0L);
        numbers.addProperty("uptime", uptime);
        return numbers;
    }

    /**
     * The same numbers in the shape the console websocket carries.
     *
     * <p>Deliberately a different shape from {@link #resources}: the interface reads its REST endpoint's
     * numbers flat ({@code network_rx_bytes}) and its websocket's numbers nested
     * ({@code network.rx_bytes}), because in a real Pterodactyl install the first is the panel's own
     * transformer and the second is the daemon's. Both parsers exist in the interface and both are used,
     * so both shapes have to be sent.
     */
    static JsonObject wireStats(Core core, Instance instance, long diskBytes) {
        JsonObject flat = resources(core, instance, diskBytes);
        JsonObject network = new JsonObject();
        network.addProperty("rx_bytes", flat.get("network_rx_bytes").getAsLong());
        network.addProperty("tx_bytes", flat.get("network_tx_bytes").getAsLong());

        JsonObject wire = new JsonObject();
        wire.addProperty("memory_bytes", flat.get("memory_bytes").getAsLong());
        wire.addProperty("cpu_absolute", flat.get("cpu_absolute").getAsDouble());
        wire.addProperty("disk_bytes", flat.get("disk_bytes").getAsLong());
        wire.add("network", network);
        wire.addProperty("uptime", flat.get("uptime").getAsLong());
        return wire;
    }

    /** How long the current run has lasted, in milliseconds; zero when it is not running. */    static long uptimeMillis(ServerRuntime runtime) {
        if (runtime == null || !runtime.state().isRunning() || runtime.startedAtMillis() <= 0) {
            return 0L;
        }
        return Math.max(0L, System.currentTimeMillis() - runtime.startedAtMillis());
    }
}
