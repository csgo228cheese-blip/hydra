package net.hydra.core;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Builds the argument vector for one child server JVM.
 *
 * <p>The instance's numbers are the only thing standing between a hundred servers and the
 * container's cgroup limit, so they are always written onto the command line explicitly
 * rather than left to a default: heap ceiling, active processor count, metaspace and direct
 * memory. The operator's own arguments are honoured - including a deliberate choice of
 * garbage collector - and every configured file is resolved relative to the instance
 * directory, which is the child's working directory.
 */
public final class MinecraftCommand {

    /** A floor so a JVM never starts with a heap too small to load a single world. */
    private static final String MIN_HEAP = "-Xms128M";

    private static final String METASPACE = "-XX:MaxMetaspaceSize";
    private static final String DIRECT_MEMORY = "-XX:MaxDirectMemorySize";
    private static final Pattern GARBAGE_COLLECTOR = Pattern.compile("-XX:[+-]Use\\w*GC");

    private MinecraftCommand() {
    }

    public static List<String> build(Path javaExecutable, Instance instance) {
        return build(javaExecutable, instance, null);
    }

    /**
     * The same, reading the JVM arguments a modpack ships when the server directory has them.
     *
     * <p>NeoForge and Forge packs put their JVM tuning in {@code user_jvm_args.txt} and their start script
     * passes it with {@code @}. We build the command line ourselves, so it is read here - with the heap flags
     * removed, because the heap is what the panel's memory setting means and a pack silently overriding it
     * would be a server the operator cannot size. Everything else the pack asks for (metaspace, GC, escaping
     * an old module system) is kept.
     */
    public static List<String> build(Path javaExecutable, Instance instance, Path directory) {
        List<String> operatorArgs = splitArguments(instance.jvmArgs());
        List<String> packArgs = userJvmArguments(directory);

        List<String> argv = new ArrayList<>();
        argv.add(javaExecutable.toString());
        argv.add(MIN_HEAP);
        argv.add("-Xmx" + instance.memoryMb() + "M");
        argv.add("-XX:ActiveProcessorCount=" + instance.cpus());
        if (operatorArgs.stream().noneMatch(MinecraftCommand::selectsGarbageCollector)
                && packArgs.stream().noneMatch(MinecraftCommand::selectsGarbageCollector)) {
            argv.add("-XX:+UseG1GC");
        }
        boolean metaspaceAsked = operatorArgs.stream().anyMatch(a -> a.startsWith(METASPACE))
                || packArgs.stream().anyMatch(a -> a.startsWith(METASPACE));
        if (!metaspaceAsked) {
            argv.add(METASPACE + "=" + sideMemoryMb(instance.memoryMb(), 256) + "M");
        }
        boolean directAsked = operatorArgs.stream().anyMatch(a -> a.startsWith(DIRECT_MEMORY))
                || packArgs.stream().anyMatch(a -> a.startsWith(DIRECT_MEMORY));
        if (!directAsked) {
            argv.add(DIRECT_MEMORY + "=1024M");
        }
        argv.add("-Dterminal.jline=false");
        argv.add("-Dterminal.ansi=true");
        argv.addAll(operatorArgs);
        argv.addAll(packArgs);
        if (instance.launchMode() == LaunchMode.ARGS_FILE) {
            // Forge and NeoForge hand the real command line to the JVM as a response file. A missing
            // file would start a JVM with nothing to run, which looks like a server that dies instantly.
            if (instance.argsFile().isBlank()) {
                throw new IllegalArgumentException("server <" + instance.id()
                        + "> is launched from an arguments file, but none is recorded; reinstall the core");
            }
            argv.add("@" + instance.argsFile());
            List<String> extra = splitArguments(instance.appArgs());
            if (!extra.isEmpty()) {
                argv.addAll(extra);
            }
            return List.copyOf(argv);
        }
        argv.add("-jar");
        argv.add(instance.jar());
        List<String> appArgs = splitArguments(instance.appArgs());
        // The proxy has no GUI to disable and rejects nothing, but `nogui` is meaningless to it. A server
        // whose record already carries `nogui` - which is what the previous core wrote - must not get it
        // twice: the command line is what the operator reads on the startup screen.
        boolean noGuiAlreadyAsked = appArgs.stream().anyMatch(argument -> argument.equalsIgnoreCase("nogui"));
        if (instance.role() != Instance.Role.PROXY && !noGuiAlreadyAsked) {
            argv.add("nogui");
        }
        if (!appArgs.isEmpty()) {
            argv.addAll(appArgs);
        }
        return List.copyOf(argv);
    }

    private static boolean selectsGarbageCollector(String argument) {
        return GARBAGE_COLLECTOR.matcher(argument).matches();
    }

    /**
     * Metaspace for a heap of this size.
     *
     * <p>A flat 512 MB is right for a vanilla server and far too small for a pack of four hundred mods, which
     * dies with {@code OutOfMemoryError: Metaspace} in the middle of loading them. One eighth of the heap,
     * between {@code minimumMb} and a gigabyte, scales with the thing that needs it without ever taking a
     * meaningful share of the container.
     */
    static int sideMemoryMb(int heapMb, int minimumMb) {
        return Math.max(minimumMb, Math.min(1024, heapMb / 8));
    }

    /**
     * The JVM arguments a modpack ships in {@code user_jvm_args.txt}, without its heap flags.
     *
     * <p>Comments start with {@code #}, one flag per line, and the file is optional: a server that has none
     * behaves exactly as it did before.
     */
    static List<String> userJvmArguments(Path directory) {
        if (directory == null) {
            return List.of();
        }
        Path file = directory.resolve("user_jvm_args.txt");
        if (!java.nio.file.Files.isRegularFile(file)) {
            return List.of();
        }
        StringBuilder flags = new StringBuilder();
        try {
            for (String line : java.nio.file.Files.readAllLines(file)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                flags.append(trimmed).append(' ');
            }
        } catch (java.io.IOException e) {
            return List.of();
        }
        List<String> parsed = new ArrayList<>();
        for (String argument : splitArguments(flags.toString().trim())) {
            if (argument.startsWith("-Xmx") || argument.startsWith("-Xms")) {
                // The heap is the panel's memory setting, not the pack's.
                continue;
            }
            parsed.add(argument);
        }
        return parsed;
    }

    /**
     * Splits an operator-supplied argument string on whitespace, honouring double quotes so a
     * value with spaces stays one argument.
     *
     * @throws IllegalArgumentException when a quote is never closed - silently dropping the
     *                                  rest of the arguments would start a server with
     *                                  settings the operator never wrote
     */
    static List<String> splitArguments(String raw) {
        List<String> arguments = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return arguments;
        }
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean started = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (inQuotes) {
                if (c == '\\' && i + 1 < raw.length() && isEscapable(raw.charAt(i + 1))) {
                    current.append(raw.charAt(++i));
                } else if (c == '"') {
                    inQuotes = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
                started = true;
            } else if (Character.isWhitespace(c)) {
                if (started) {
                    arguments.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
            } else {
                current.append(c);
                started = true;
            }
        }
        if (inQuotes) {
            throw new IllegalArgumentException("unbalanced quote in arguments: <" + raw + ">");
        }
        if (started) {
            arguments.add(current.toString());
        }
        return arguments;
    }

    private static boolean isEscapable(char c) {
        return c == '"' || c == '\\';
    }
}
