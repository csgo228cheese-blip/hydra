package net.hydra.core;

/**
 * How a server is started, because not every core launches the same way.
 *
 * <p>Paper, Purpur, Vanilla, Fabric and Velocity are all "here is a jar, run it". Forge and NeoForge
 * are not: from 1.17 on, their installer writes a classpath plus main class into a response file
 * ({@code unix_args.txt}) and the server is started with {@code java @that/file}. Pretending otherwise
 * would mean a server that starts and immediately dies with "no main manifest attribute".
 */
public enum LaunchMode {
    /** {@code java ... -jar <jar> nogui} - every jar-based core. */
    JAR,
    /** {@code java ... @<argsFile>} - the file an installer generated. */
    ARGS_FILE
}
