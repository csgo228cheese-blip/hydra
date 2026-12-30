package net.hydra.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The composition root: every server that exists, every server that runs, and the rules that
 * stop the operator from asking for something the container cannot survive.
 *
 * <p>Two refusals are worth more than the rest. A port may belong to exactly one server, and
 * one of the ports belongs to the core's own API - otherwise a server would come up on the
 * port the panel talks to. And the sum of the running servers' memory limits may not exceed the
 * memory the host gave the container, or the kernel will start killing processes that were
 * promised memory. The ceiling is checked when a server actually starts, not when it is
 * created: stopping a server frees its share immediately, which is what an operator expects.
 */
public final class Core implements AutoCloseable {

    /** How a runtime is built; the seam that lets tests start a fake server instead of a jar. */
    public interface RuntimeFactory {
        ServerRuntime create(Instance instance, Path directory) throws IOException;
    }

    /**
     * How long a server is given to answer `stop` before anything is forced.
     *
     * <p>Ten minutes, the same window Wings gives a container, and for the same reason: a stop is a request to
     * save and shut down, and a world that is cut mid-save is a world that is damaged. A thirty-second window
     * was measured to be too short - a save of a just-generated world took fifteen seconds here on a tiny
     * world, and a modpack's is larger - so the window is generous and the impatience is handled by the
     * operator instead: `kill` forces the server at once, and the interface offers it while a server is
     * stopping.
     */
    public static final Duration DEFAULT_STOP_GRACE = Duration.ofMinutes(10);

    private final Path root;
    private final CoreConfig config;
    private final InstanceStore store;
    private final RuntimeFactory runtimeFactory;
    private final JavaResolver javaResolver;
    private final InstallerRunner installerRunner;
    private final Map<String, ServerRuntime> runtimes = new ConcurrentHashMap<>();
    private boolean closed;

    /**
     * How long each server this core started is given to answer `stop` when the core itself is ending.
     *
     * <p>A minute less than the window the host gives the container: the host's own patience runs out with a
     * SIGKILL, and being killed in the middle of the last server's save is worse than giving up a little
     * earlier ourselves.
     */
    private static final Duration SHUTDOWN_GRACE = Duration.ofMinutes(9);

    /**
     * How an installer is executed. Injected because a Forge install is a minute-long external program,
     * and a test for "the installer ran, wrote its arguments file, and the server was reconfigured"
     * should not need the internet or a real Forge download.
     */
    public interface InstallerRunner {
        int run(List<String> command, Path directory, Duration timeout, java.util.function.Consumer<String> output)
                throws IOException, InterruptedException;
    }

    /**
     * The JVM a server (or an installer) should run on, given the Java version its configuration asks for.
     * A seam, because the host has exactly one Java and Minecraft needs several.
     */
    public interface JavaResolver {
        Path executableFor(String majorVersion) throws IOException;

        /**
         * The JVM for that version when it is already available, or null when it would have to be fetched.
         *
         * <p>Asking for a JVM and getting one downloaded is right when a server is about to start; it is
         * wrong for a screen that only prints the command line, which would then spend a minute and fifty
         * megabytes answering a page view. So displaying goes through this one.
         */
        default Path existingFor(String majorVersion) throws IOException {
            return executableFor(majorVersion);
        }
    }

    /** How long Forge and NeoForge are given to install before we call it dead. */
    private static final Duration INSTALLER_TIMEOUT = Duration.ofMinutes(15);

    /** The file names Forge and NeoForge generate, in the order we prefer them on this host. */
    private static final List<String> ARGS_FILE_NAMES = List.of("unix_args.txt", "win_args.txt");

    public Core(Path root, CoreConfig config, RuntimeFactory runtimeFactory) {
        this(root, config, runtimeFactory, (JavaResolver) null, ProcessRunner::run);
    }

    /** Every server and installer runs on this one JVM: how a host that has a single Java works. */
    public Core(Path root, CoreConfig config, RuntimeFactory runtimeFactory, Path javaExecutable) {
        this(root, config, runtimeFactory, major -> javaExecutable, ProcessRunner::run);
    }

    /** A JVM per Java version: the resolver decides, and may fetch one. */
    public Core(Path root, CoreConfig config, RuntimeFactory runtimeFactory, JavaResolver javaResolver) {
        this(root, config, runtimeFactory, javaResolver, ProcessRunner::run);
    }

    /**
     * @param javaResolver    the JVM to run a server or installer on, or null when this core only ever
     *                        uses the JVMs its callers build into the runtime factory
     * @param installerRunner how installers are executed
     */
    public Core(Path root, CoreConfig config, RuntimeFactory runtimeFactory, JavaResolver javaResolver,
                InstallerRunner installerRunner) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.config = Objects.requireNonNull(config, "config");
        this.runtimeFactory = Objects.requireNonNull(runtimeFactory, "runtimeFactory");
        this.javaResolver = javaResolver;
        this.installerRunner = Objects.requireNonNull(installerRunner, "installerRunner");
        this.store = new InstanceStore(stateFile());
    }

    /** Production wiring: every server is a child process of the given JVM. */
    public static Core withJavaExecutable(Path root, CoreConfig config, Path javaExecutable) {
        Objects.requireNonNull(javaExecutable, "javaExecutable");
        return new Core(root, config,
                (instance, directory) -> SubprocessRuntime.of(instance, directory, javaExecutable),
                javaExecutable);
    }

    /**
     * Production wiring with a JVM per Java version: each server runs on the version its own configuration
     * asks for, which the resolver provides - by finding it on the host or by fetching a portable one.
     *
     * <p>The resolver is asked when a child is about to start, never when a runtime is created. Creating one
     * is what showing a server to an operator does - its page, its console, a backup that writes a line into
     * it - and a page view that downloaded half a megabyte of JVM inside its own request would be answered to
     * a browser that had already timed out.
     */
    public static Core withJavaResolver(Path root, CoreConfig config, JavaResolver resolver) {
        Objects.requireNonNull(resolver, "resolver");
        return new Core(root, config,
                (instance, directory) -> SubprocessRuntime.of(instance, directory,
                        () -> resolver.executableFor(instance.javaVersion())),
                resolver);
    }

    public CoreConfig config() {
        return config;
    }

    public Path root() {
        return root;
    }

    public Path stateFile() {
        return root.resolve("runtime").resolve("state.json");
    }

    /** The folder every server this core creates lives in. */
    public Path instancesRoot() {
        return root.resolve("instances");
    }

    /** The folder the previous core kept its servers in; still read, so that renaming it is optional. */
    public Path legacyInstancesRoot() {
        return root.resolve("servers");
    }

    /**
     * Where one server's files live.
     *
     * <p>The folder name belongs to the instance, not to its id, for one reason: a server that existed
     * before this core did keeps the folder its previous orchestrator created. Renaming somebody's
     * world folder to make a record tidier is not a trade this core makes, so the id and the folder
     * are two separate values and this is the only place that turns one into a path.
     *
     * <p>A folder is looked for under {@code instances/} first and under the previous core's
     * {@code servers/} second, which is what makes "drop the jar in and start it" true: the old folder
     * does not have to be renamed, and the first one that exists wins.
     */
    public Path instanceDirectory(Instance instance) {
        Path primary = instancesRoot().resolve(instance.directory()).normalize();
        if (Files.isDirectory(primary)) {
            return primary;
        }
        Path legacy = legacyInstancesRoot().resolve(instance.directory()).normalize();
        return Files.isDirectory(legacy) ? legacy : primary;
    }

    /** The directory of a server by id; for an unknown id, the folder of that name. */
    public Path instanceDirectory(String id) {
        return store.get(id).map(this::instanceDirectory).orElseGet(() -> instancesRoot().resolve(id).normalize());
    }

    public List<Instance> instances() {
        return store.all();
    }

    /**
     * Takes over the servers a previous orchestrator left behind, under {@code instances/} and under the
     * folder name that orchestrator used ({@code servers/}).
     *
     * <p>This is what makes "drop the jar in and start it" true: every folder that no instance claims
     * becomes a server, with the settings the old {@code data/servers.json} recorded where it still exists
     * and with what the folder itself says where it does not. Nothing inside those folders is written,
     * moved or renamed - the old jar can be put back and the old core will find everything as it was.
     *
     * @return one line per server adopted, per server skipped and per failure, for the boot banner
     */
    public synchronized List<String> adoptExisting() {
        Adoption.Report report;
        try {
            report = Adoption.scan(instancesRoot(), legacyInstancesRoot(), root.resolve("data").resolve("servers.json"),
                    store.all(), config);
        } catch (IOException e) {
            return List.of("could not read " + instancesRoot() + ": " + e.getMessage());
        }
        List<String> notes = new ArrayList<>(report.notes());
        for (Instance instance : report.adopted()) {
            try {
                store.put(instance);
            } catch (IOException | IllegalArgumentException e) {
                notes.add("could not record <" + instance.id() + ">: " + e.getMessage());
            }
        }
        return List.copyOf(notes);
    }

    /** Anything that was dropped or moved aside while loading the state file. */
    public String recoveryReport() {
        return store.recoveryReport();
    }

    /**
     * Installs that never finished, for an operator who is wondering why a server has no jar.
     *
     * <p>Read from the note each install leaves in its server's directory, which is the only thing that
     * survives a container being killed mid-install; see {@link Installs}.
     */
    public List<String> interruptedInstalls() {
        List<String> notes = new ArrayList<>();
        for (Instance instance : store.all()) {
            Installs.unfinished(instanceDirectory(instance))
                    .ifPresent(note -> notes.add(note + " (server " + instance.id() + ")"));
        }
        return notes;
    }

    public Optional<ServerRuntime> runtime(String id) {
        return Optional.ofNullable(runtimes.get(id));
    }

    /**
     * How many servers are running right now.
     *
     * <p>Counted over the runtimes that already exist rather than by asking for one per instance: a server that
     * never started has no runtime yet, and asking for one would create it.
     */
    public int runningCount() {
        int running = 0;
        for (ServerRuntime runtime : runtimes.values()) {
            if (runtime.state().isRunning()) {
                running++;
            }
        }
        return running;
    }

    /**
     * Registers a server and prepares its directory.
     *
     * @throws CoreException {@code INVALID} for an unsafe id or bad configuration,
     *                       {@code CONFLICT} for a duplicate id or a taken port
     */
    public synchronized Instance create(Instance instance) throws CoreException {
        Objects.requireNonNull(instance, "instance");
        if (!InstanceStore.isValidId(instance.id())) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "server id <" + instance.id() + "> is not usable as a directory name");
        }
        if (store.get(instance.id()).isPresent()) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "a server with id <" + instance.id() + "> already exists");
        }
        checkPortIsFree(instance);
        checkDirectoryIsFree(instance);
        Path directory = instanceDirectory(instance);
        try {
            Files.createDirectories(directory);
            ChildServerFiles.apply(directory, instance);
            store.put(instance);
            return instance;
        } catch (IOException e) {
            // The directory is left in place: it may already hold files the operator uploaded,
            // and a failed create is not a reason to delete their data.
            throw new CoreException(CoreException.Kind.FAILED,
                    "could not create server <" + instance.id() + ">: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new CoreException(CoreException.Kind.INVALID, e.getMessage(), e);
        }
    }

    /**
     * Replaces the stored settings of an existing server - memory, CPU count, jar, JVM and
     * application arguments, port, bind address, proxy role. Looking at the server's files is
     * part of this: the port in {@code server.properties} has to follow the configuration, or
     * the panel would show one port and the server would listen on another.
     *
     * <p>A running server keeps its current settings until it is restarted, because the settings
     * only exist as a command line once the process starts.
     *
     * @throws CoreException {@code NOT_FOUND} for an unknown id, {@code CONFLICT} for a port
     *                       that is taken, {@code FAILED} when the change cannot be persisted
     */
    public synchronized Instance update(Instance instance) throws CoreException {
        Objects.requireNonNull(instance, "instance");
        requireInstance(instance.id());
        checkPortIsFree(instance);
        checkDirectoryIsFree(instance);
        try {
            store.put(instance);
            ChildServerFiles.apply(instanceDirectory(instance), instance);
            return instance;
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "could not save the settings of <" + instance.id() + ">: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new CoreException(CoreException.Kind.INVALID, e.getMessage(), e);
        }
    }

    /** Apply a change to the current settings, even if a download or another request took time. */
    public synchronized Instance update(String id, java.util.function.UnaryOperator<Instance> change)
            throws CoreException {
        Instance updated = change.apply(requireInstance(id));
        if (!id.equals(updated.id())) {
            throw new IllegalArgumentException("a settings change cannot rename a server id");
        }
        return update(updated);
    }

    private void checkPortIsFree(Instance instance) throws CoreException {
        java.util.Set<Integer> requested = new java.util.HashSet<>();
        requested.add(instance.port());
        instance.allocations().forEach(extra -> requested.add(extra.port()));
        if (requested.contains(config.listenPort())) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "port " + config.listenPort() + " is where the core's own API listens");
        }
        for (Instance existing : store.all()) {
            if (existing.id().equals(instance.id())) {
                continue;
            }
            int taken = requested.contains(existing.port()) ? existing.port()
                    : existing.allocations().stream().mapToInt(Instance.Allocation::port)
                            .filter(requested::contains).findFirst().orElse(0);
            if (taken != 0) {
                throw new CoreException(CoreException.Kind.CONFLICT,
                        "port " + taken + " is already used by server <" + existing.id() + ">");
            }
        }
    }

    /** Two servers sharing a folder would fight over the same world, jar and console. */
    private void checkDirectoryIsFree(Instance instance) throws CoreException {
        for (Instance existing : store.all()) {
            if (!existing.id().equals(instance.id()) && existing.directory().equals(instance.directory())) {
                throw new CoreException(CoreException.Kind.CONFLICT,
                        "folder <" + instance.directory() + "> already belongs to server <" + existing.id() + ">");
            }
        }
    }

    /** How long a server's disk usage is trusted before it is walked again. */
    private static final long DISK_CACHE_MILLIS = 10_000L;

    /** Disk figures, so a limit check does not walk a twenty-gigabyte world on every keystroke saved. */
    private final Map<String, long[]> diskCache = new ConcurrentHashMap<>();

    /** Set when a core update took the running servers over; see {@link #releaseForHandover()}. */
    private volatile boolean handedOver;

    /**
     * The runtime for a server, created if it does not exist yet but not started. The console exists
     * from this point on, which is what makes an install's progress visible before the first start.
     */
    public synchronized ServerRuntime runtimeFor(String id) throws CoreException {
        ServerRuntime existing = runtimes.get(id);
        if (existing != null) {
            return existing;
        }
        Instance instance = requireInstance(id);
        try {
            ServerRuntime runtime = runtimeFactory.create(instance, instanceDirectory(instance));
            runtimes.put(id, runtime);
            return runtime;
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the runtime for <" + id + "> could not be created: " + e.getMessage(), e);
        }
    }

    /**
     * Installs a server core: downloads it, proves it arrived intact, and points the instance at it.
     *
     * <p>Progress is reported through the caller's consumer so the core stays free of any notion of
     * where a console or a websocket lives. A download that fails its checksum leaves the instance
     * exactly as it was.
     *
     * <p>The attempt is written down before the first byte is fetched and cleared only when it finished, so
     * that a container killed in the middle of an install is reported on the next boot rather than silently
     * leaving a server with no jar; see {@link Installs}.
     */
    public Software install(String id, Software software, java.util.function.Consumer<String> progress)
            throws CoreException {
        Path directory = instanceDirectory(requireInstance(id));
        Installs.started(directory, software.describe());
        try {
            Software installed = installInto(id, software, progress);
            Installs.finished(directory);
            return installed;
        } catch (CoreException e) {
            Installs.failed(directory, e.getMessage());
            progress.accept("install failed: " + e.getMessage());
            // Also on the core's own output: this is the console the hosting panel shows, and an operator who
            // pressed Install there has to see why the server still has no jar.
            System.out.println("[hydra] the install of " + software.describe() + " for " + id + " failed: "
                    + e.getMessage());
            throw e;
        }
    }

    /** The install itself, with the note about its outcome kept by {@link #install}. */
    private Software installInto(String id, Software software, java.util.function.Consumer<String> progress)
            throws CoreException {
        Instance instance = requireInstance(id);
        ServerRuntime runtime = runtimeFor(id);
        if (runtime.state().isRunning()) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "stop <" + id + "> before installing over its jar");
        }
        String declaredSize = software.size() > 0 ? " (" + (software.size() / (1024 * 1024)) + " MB)" : "";
        requireDiskRoom(instance, software.size(), "installing " + software.describe());
        // The JVM this software will run on is fetched before the jar is. An install is where an operator
        // expects to wait for a download and where the interface streams its progress; the first start of the
        // server must not be a request that waits for fifty megabytes of JVM to arrive before the process does.
        fetchJvm(software.minimumJava(), progress);
        String total = software.size() > 0 ? (software.size() / (1024 * 1024)) + " MB" : "an unknown size";
        progress.accept("Downloading " + software.describe() + " from " + software.provider() + declaredSize);
        try {
            new Downloader().download(software, instanceDirectory(instance),
                    bytes -> progress.accept("  " + (bytes / (1024 * 1024)) + " MB of " + total));
        } catch (Downloader.ChecksumMismatchException e) {
            throw new CoreException(CoreException.Kind.FAILED, e.getMessage(), e);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED, "the download failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CoreException(CoreException.Kind.FAILED, "the download was interrupted", e);
        }
        progress.accept(software.fileName() + " verified and in place");
        if (software.installerRequired()) {
            return installWithInstaller(instance, software, progress);
        }
        update(id, current -> current.withJar(software.fileName()).withLaunch(LaunchMode.JAR, "")
                .withJavaVersion(String.valueOf(software.minimumJava()))
                .withSoftware(software.provider(), software.version()));
        progress.accept("Ready: " + software.describe());
        return software;
    }

    /**
     * Forge and NeoForge are not a jar with a main class: their installer writes the classpath and the
     * entry point into an arguments file, and the server is started from that file. So the install is
     * not finished when the download is - it is finished when the installer has succeeded and we have
     * found what it wrote.
     */
    private Software installWithInstaller(Instance instance, Software software,
                                          java.util.function.Consumer<String> progress) throws CoreException {
        Path installerJvm;
        try {
            installerJvm = resolveJvm(String.valueOf(software.minimumJava()));
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the " + software.providerName() + " installer needs Java " + software.minimumJava()
                            + ": " + e.getMessage(), e);
        }
        Path directory = instanceDirectory(instance);
        List<String> command = List.of(installerJvm.toString(), "-jar", software.fileName(), "--installServer");
        progress.accept("Running the " + software.providerName() + " installer; this takes a few minutes");
        int exit;
        try {
            exit = installerRunner.run(command, directory, INSTALLER_TIMEOUT, progress);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the " + software.providerName() + " installer could not run: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CoreException(CoreException.Kind.FAILED,
                    "the " + software.providerName() + " installer was interrupted", e);
        }
        if (exit != 0) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the " + software.providerName() + " installer exited with code " + exit
                            + "; the server was left as it was");
        }
        // Before 1.17 Forge wrote a runnable jar. Match this exact build so an old
        // installation or the vanilla jar in the same directory can never win.
        if ("forge".equals(software.provider()) && Versions.compare(software.version(), "1.17") < 0) {
            String base = "forge-" + software.version() + "-" + software.buildId();
            for (String jar : List.of(base + ".jar", base + "-universal.jar")) {
                if (Files.isRegularFile(directory.resolve(jar))) {
                    update(instance.id(), current -> current.withJar(jar).withLaunch(LaunchMode.JAR, "")
                            .withJavaVersion(String.valueOf(software.minimumJava()))
                            .withSoftware(software.provider(), software.version()));
                    progress.accept("Ready: " + software.describe() + " (" + jar + ")");
                    return software;
                }
            }
            throw new CoreException(CoreException.Kind.FAILED, "The Forge installer did not produce " + base + ".jar");
        }
        String argsFile;
        try {
            argsFile = findArgumentsFile(directory);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the installer's output could not be read: " + e.getMessage(), e);
        }
        if (argsFile == null) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the " + software.providerName() + " installer did not write an arguments file, so there is"
                            + " nothing to start; check the installer's output above");
        }
        update(instance.id(), current -> current.withLaunch(LaunchMode.ARGS_FILE, argsFile)
                .withJavaVersion(String.valueOf(software.minimumJava()))
                .withSoftware(software.provider(), software.version()));
        progress.accept("Started from " + argsFile);
        progress.accept("Ready: " + software.describe());
        return software;
    }

    /**
     * Runs the loader installer a modpack ships instead of installing the loader itself.
     *
     * <p>A ready-made server pack sometimes contains the NeoForge or Forge installer rather than the result of
     * running it: the arguments file that actually starts the server has to be produced on this host. This is
     * the same run the catalogue's own install does, pointed at a jar that came out of the pack.
     */
    public void runPackInstaller(String id, String installerJar, java.util.function.Consumer<String> progress)
            throws CoreException {
        Instance instance = requireInstance(id);
        Path directory = instanceDirectory(instance);
        if (!Files.isRegularFile(directory.resolve(installerJar))) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "the pack's installer <" + installerJar + "> is missing from " + directory);
        }
        Path jvm;
        try {
            jvm = resolveJvm(instance.javaVersion());
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the installer needs Java " + instance.javaVersion() + ": " + e.getMessage(), e);
        }
        progress.accept("  running the loader installer the pack ships: " + installerJar);
        int exit;
        try {
            exit = installerRunner.run(List.of(jvm.toString(), "-jar", installerJar, "--installServer"), directory,
                    INSTALLER_TIMEOUT, progress);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED, "the installer could not run: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CoreException(CoreException.Kind.FAILED, "the installer was interrupted", e);
        }
        if (exit != 0) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the loader installer exited with code " + exit);
        }
        String argsFile;
        try {
            argsFile = findArgumentsFile(directory);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the installer's output could not be read: " + e.getMessage(), e);
        }
        if (argsFile == null) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the loader installer wrote no arguments file, so there is nothing to start");
        }
        update(instance.id(), current -> current.withLaunch(LaunchMode.ARGS_FILE, argsFile));
        progress.accept("  started from " + argsFile);
    }

    /**
     * The file the installer generated. Which one depends on the platform the installer ran on, and where
     * it sits depends on the loader and its version, so it is found rather than assumed.
     */
    private static String findArgumentsFile(Path directory) throws IOException {
        List<String> preferred = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? List.of("win_args.txt", "unix_args.txt")
                : ARGS_FILE_NAMES;
        for (String name : preferred) {
            try (java.util.stream.Stream<Path> files = Files.walk(directory, 12)) {
                java.util.Optional<Path> found = files
                        .filter(Files::isRegularFile)
                        .filter(candidate -> name.equals(String.valueOf(candidate.getFileName())))
                        .findFirst();
                if (found.isPresent()) {
                    return directory.relativize(found.get()).toString().replace('\\', '/');
                }
            } catch (java.nio.file.NoSuchFileException e) {
                return null;
            }
        }
        return null;
    }

    private void prepareNetwork(Instance instance) throws CoreException {
        try {
            if (instance.role() == Instance.Role.PROXY) {
                List<Instance> backends = instances().stream()
                        .filter(candidate -> candidate.role() == Instance.Role.SERVER)
                        .toList();
                ProxyNetwork.configureProxy(instanceDirectory(instance), instance, backends);
                return;
            }
            Optional<Instance> proxy = instances().stream()
                    .filter(candidate -> candidate.role() == Instance.Role.PROXY)
                    .findFirst();
            if (proxy.isPresent()) {
                boolean bungeeCord = "bungeecord".equalsIgnoreCase(proxy.orElseThrow().software());
                String secret = bungeeCord ? ""
                        : ProxyNetwork.forwardingSecret(instanceDirectory(proxy.orElseThrow()));
                ProxyNetwork.configureBackend(instanceDirectory(instance), secret, bungeeCord);
            }
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the network configuration could not be written: " + e.getMessage(), e);
        }
    }

    /**
     * Starts a server, refusing when its jar is missing or when its memory would take the
     * container past the limit the host gave us.
     */
    public synchronized ServerRuntime start(String id) throws CoreException {
        Instance instance = requireInstance(id);
        ServerRuntime existing = runtimes.get(id);
        if (existing instanceof AdoptedRuntime && !existing.isAlive()) {
            // A server that was taken over and is not running any more, whether it died or was stopped: an adopted
            // runtime can only signal a process it once found, it cannot start one, so the leftover is let go of and
            // the server starts the ordinary way - as a child of this core, with its console on a pipe and its
            // commands on its own standard input. Waiting for the state to still say "running" was why a server
            // stopped after an update could not be started again.
            runtimes.remove(id, existing);
            existing.close();
            existing = null;
            PidFile.delete(instanceDirectory(instance));
        }
        if (existing != null && existing.state().isRunning()) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "server <" + id + "> is already " + existing.state().wire());
        }

        Path directory = instanceDirectory(instance);
        if (instance.launchMode() == LaunchMode.ARGS_FILE) {
            // Forge and NeoForge have no jar of their own: what has to be there is the arguments file their
            // installer wrote. Asking for a jar here made every Forge and NeoForge server unstartable.
            if (instance.argsFile().isBlank()
                    || !Files.isRegularFile(directory.resolve(instance.argsFile()))) {
                throw new CoreException(CoreException.Kind.INVALID,
                        "the arguments file <" + instance.argsFile() + "> is missing from " + directory
                                + "; reinstall the core");
            }
        } else if (!Files.isRegularFile(directory.resolve(instance.jar()))) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "server jar <" + instance.jar() + "> is missing from " + directory
                            + "; install a server jar first");
        }

        int wanted = runningMemoryMb() + instance.memoryMb();
        if (config.memoryLimitMb() > 0 && wanted > config.memoryLimitMb()) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "starting <" + id + "> would need " + wanted + " MB of the container's "
                            + config.memoryLimitMb() + " MB");
        }
        // The files this core owns are written before the process starts: the port it has to listen on, and the
        // RCON a core that did not start it needs in order to write to its console. Applying them only when a
        // server is created or edited is why a legacy server kept `enable-rcon=false` for ever, and why its
        // console was read-only after the first core update took it over.
        try {
            ChildServerFiles.apply(directory, instance);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the settings of <" + id + "> could not be written: " + e.getMessage(), e);
        }
        // Written before the process starts: a proxy that comes up with yesterday's server list is a
        // server that exists and cannot be reached.
        prepareNetwork(instance);

        ServerRuntime runtime = existing;
        if (runtime != null && !runtime.instance().equals(instance)) {
            // The operator changed the configuration; a runtime built for the old one would
            // keep running the old numbers.
            runtimes.remove(id);
            runtime.close();
            runtime = null;
        }
        if (runtime == null) {
            try {
                runtime = runtimeFactory.create(instance, directory);
            } catch (IOException e) {
                throw new CoreException(CoreException.Kind.FAILED,
                        "could not prepare server <" + id + ">: " + e.getMessage(), e);
            }
            runtimes.put(id, runtime);
        }
        try {
            runtime.start();
        } catch (IOException e) {
            runtimes.remove(id);
            runtime.close();
            throw new CoreException(CoreException.Kind.FAILED,
                    "could not start server <" + id + ">: " + e.getMessage(), e);
        }
        return runtime;
    }

    /**
     * Downloads a plugin, mod or datapack into the directory its server actually reads, verifying the
     * checksum the catalogue published. The directory is one of three known names, so a caller cannot
     * turn "install a plugin" into "write anywhere inside the server".
     */
    public java.nio.file.Path installContent(String id, String fileName, String url, String sha1, String directory)
            throws CoreException {
        Instance instance = requireInstance(id);
        if (!ServerLayout.isContentDirectory(directory)) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "refusing to install into <" + directory + ">: not a place a server reads content from");
        }
        Software download = new Software("marketplace", "Marketplace", "", "", fileName, url,
                sha1 == null ? "" : sha1.trim(),
                sha1 == null || sha1.isBlank() ? Software.Checksum.NONE : Software.Checksum.SHA1, 0L, 0, List.of(),
                false);
        try {
            return new Downloader().download(download, instanceDirectory(instance).resolve(directory));
        } catch (Downloader.ChecksumMismatchException e) {
            throw new CoreException(CoreException.Kind.FAILED, e.getMessage(), e);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED, "the download failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CoreException(CoreException.Kind.FAILED, "the download was interrupted", e);
        }
    }

    /**
     * Fetches the JVM for a Java version, reporting it to whoever asked for the install.
     *
     * <p>A failure is not fatal here and is not hidden either: the jar is installed either way, the reason
     * is on the server's console, and a start reports the same reason if the JVM is still missing then.
     */
    private void fetchJvm(int minimumJava, java.util.function.Consumer<String> progress) {
        if (javaResolver == null || minimumJava <= 0) {
            return;
        }
        try {
            Path executable = resolveJvm(String.valueOf(minimumJava));
            progress.accept("Java " + minimumJava + " is ready: " + executable);
        } catch (IOException e) {
            progress.accept("Java " + minimumJava + " could not be fetched: " + e.getMessage());
        }
    }

    /** The JVM for a Java version, or a refusal that says why there is none. */
    private Path resolveJvm(String majorVersion) throws IOException {
        Path executable = javaResolver == null ? null : javaResolver.executableFor(majorVersion);
        if (executable == null) {
            throw new IOException("this core has no JVM configured for Java " + majorVersion);
        }
        return executable;
    }

    /**
     * The JVM for a Java version, fetching a portable one first when it is not on this host.
     *
     * <p>For the callers where a download is expected and visible: an install, or an operator choosing a
     * Java version on a server's startup screen. Both happen where the interface can show progress and wait,
     * which is exactly what a start is not: this way the first start of a server finds its JVM already there.
     */
    public Path javaFor(String majorVersion) throws CoreException {
        try {
            return resolveJvm(majorVersion);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED, e.getMessage(), e);
        }
    }

    /** The JVM for a Java version if this host already has one, without fetching anything. */
    public Optional<Path> existingJavaFor(String majorVersion) {
        JavaResolver resolver = javaResolver;
        if (resolver == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(resolver.existingFor(majorVersion));
        } catch (IOException e) {
            // A resolver that cannot answer is a resolver with nothing to offer; the caller fetches instead.
            return Optional.empty();
        }
    }

    /**
     * The command line this server will actually be started with, exactly as the child will see it - 
     * including the heap ceiling and the processor count the core adds.
     *
     * <p>The panel shows this on the startup screen, and a line that leaves out {@code -Xmx} is a line that
     * makes an operator ask whether their memory setting does anything at all.
     */
    public List<String> commandLine(Instance instance) {
        Path java = null;
        try {
            java = javaResolver == null ? null : javaResolver.existingFor(instance.javaVersion());
        } catch (IOException e) {
            // Not provisioned yet: the line is still worth showing, with the JVM the host has.
            java = null;
        }
        return MinecraftCommand.build(java == null ? Path.of("java") : java, instance, instanceDirectory(instance));
    }

    /**
     * An open RCON connection to a running server. The port and the password are read from the server's own
     * server.properties, so the two can never disagree with what the server was actually started with.
     */
    public Rcon rcon(String id) throws CoreException {
        Instance instance = requireInstance(id);
        ServerProperties properties;
        try {
            properties = ServerProperties.read(instanceDirectory(instance).resolve("server.properties"));
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "could not read the settings of <" + id + ">: " + e.getMessage(), e);
        }
        if (!"true".equalsIgnoreCase(properties.get("enable-rcon").orElse(""))) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "server <" + id + "> has RCON switched off, so it cannot be asked who is playing");
        }
        int port;
        try {
            port = Integer.parseInt(properties.get("rcon.port").orElse(""));
        } catch (NumberFormatException e) {
            throw new CoreException(CoreException.Kind.INVALID,
                    "server <" + id + "> has no usable rcon.port in its server.properties");
        }
        try {
            return new Rcon("127.0.0.1", port, properties.get("rcon.password").orElse(""));
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "server <" + id + "> did not answer on its RCON: " + e.getMessage(), e);
        }
    }

    /** Who is playing, from the server's own list command. */
    public List<String> players(String id) throws CoreException {
        try (Rcon rcon = rcon(id)) {
            return rcon.players();
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "the player list of <" + id + "> could not be read: " + e.getMessage(), e);
        }
    }

    /** Stops a server gracefully. A server that is not running is a no-op, as the panel expects. */
    public void stop(String id, Duration grace) throws CoreException {
        requireInstance(id);
        ServerRuntime runtime = runtimes.get(id);
        if (runtime != null) {
            runtime.stop(grace);
        }
    }

    public void kill(String id) throws CoreException {
        requireInstance(id);
        ServerRuntime runtime = runtimes.get(id);
        if (runtime != null) {
            runtime.kill();
        }
    }

    public void command(String id, String line) throws CoreException {
        requireInstance(id);
        ServerRuntime runtime = runtimes.get(id);
        if (runtime == null || runtime.state() == ServerState.OFFLINE) {
            throw new CoreException(CoreException.Kind.CONFLICT, "server <" + id + "> is not running");
        }
        try {
            runtime.command(line);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.CONFLICT,
                    "could not send a command to <" + id + ">: " + e.getMessage(), e);
        }
    }

    /**
     * Stops a server and deletes it. The files go first: if the deletion fails the server stays
     * registered and the operation can be retried, instead of leaving an entry pointing at
     * files that are half gone.
     */
    public synchronized void destroy(String id) throws CoreException {
        Instance instance = requireInstance(id);
        ServerRuntime runtime = runtimes.remove(id);
        if (runtime != null) {
            runtime.close();
        }
        try {
            FileTree.deleteRecursively(instanceDirectory(instance));
            store.remove(id);
        } catch (IOException e) {
            throw new CoreException(CoreException.Kind.FAILED,
                    "could not delete the files of <" + id + ">: " + e.getMessage(), e);
        }
    }

    /**
     * Starts every server marked autostart, proxies first so that backends come up behind a
     * working front door, and reports the failures instead of stopping at the first one: one
     * broken server must not keep the rest of the world offline.
     */
    public List<String> startAutostart() {
        List<Instance> ordered = new ArrayList<>(store.all());
        ordered.sort((a, b) -> Integer.compare(rank(a), rank(b)));
        List<String> failures = new ArrayList<>();
        for (Instance instance : ordered) {
            if (!instance.autostart()) {
                continue;
            }
            if (runtime(instance.id()).map(ServerRuntime::isAlive).orElse(false)) {
                // Already running: this is what a core that has just taken over sees, and starting it again
                // would be refused anyway - a new core must not fight the servers the old one left it.
                continue;
            }
            try {
                start(instance.id());
            } catch (CoreException e) {
                failures.add(instance.id() + ": " + e.getMessage());
            }
        }
        return failures;
    }

    /**
     * Takes over the servers a previous core left running.
     *
     * <p>This is the other half of a hot update: the new core cannot inherit the old process's pipes, so each
     * running server is found by its pid file, its console is read from the log it writes anyway, and its
     * commands go over RCON. Nothing about the Minecraft server changes - it never learns that the core
     * beneath it was replaced.
     */
    public List<String> adoptRunning() {
        List<String> adopted = new ArrayList<>();
        for (Instance instance : instances()) {
            if (runtimes.containsKey(instance.id())) {
                continue;
            }
            Optional<AdoptedRuntime> attached = AdoptedRuntime.attach(instance, instanceDirectory(instance),
                    this::openRcon);
            if (attached.isPresent()) {
                AdoptedRuntime runtime = attached.orElseThrow();
                runtimes.put(instance.id(), runtime);
                // The pid file is the only thing two cores share, and it has to say what this one knows: a stop that
                // goes wrong leaves that file as the last record of a running server, and a core that adopted the
                // server without renewing the record would be the last to know it is there.
                PidFile.write(instanceDirectory(instance), runtime.pid());
                if (!ChildServerFiles.rconEnabled(instanceDirectory(instance))) {
                    // Said once, here, where the operator reads the server's console: a taken-over server whose
                    // settings have no RCON can be read and not written, and the fix is one restart.
                    runtime.console().append(instance.role() == Instance.Role.PROXY
                            ? "[hydra] its console can only be read from here: a proxy has no RCON, and the core that"
                                    + " started this one has the only pipe into it. Restarting it once from the panel"
                                    + " gives it a console this core can write to."
                            : "[hydra] its console can only be read from here: its RCON is switched off, and a core"
                                    + " that did not start it has no pipe to write to. Restarting it once from the"
                                    + " panel turns RCON on and writes the port and password down, and its console is"
                                    + " writable from then on.");
                }
                adopted.add(instance.id() + " (pid " + runtime.pid() + ")");
            }
        }
        return adopted;
    }

    /** RCON for a server this core did not start, with the refusal turned into what the caller can report. */
    private Rcon openRcon(Instance instance, Path directory) throws IOException {
        try {
            return rcon(instance.id());
        } catch (CoreException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Lets go of every running server so a new core can take them over, and remembers that they are no longer
     * ours: stopping the panel or stopping this process must never stop them.
     */
    public void releaseForHandover() {
        handedOver = true;
        for (ServerRuntime runtime : runtimes.values()) {
            runtime.release();
        }
    }

    /** True once a core update has taken the running servers over. */
    public boolean handedOver() {
        return handedOver;
    }

    /** Bytes used by one server's directory, for the panel's disk figure. */
    public long diskBytes(String id) {
        long now = System.currentTimeMillis();
        long[] cached = diskCache.get(id);
        if (cached != null && now - cached[1] < DISK_CACHE_MILLIS) {
            return cached[0];
        }
        long size;
        try {
            size = FileTree.size(instanceDirectory(id));
        } catch (IOException e) {
            size = 0L;
        }
        diskCache.put(id, new long[]{size, now});
        return size;
    }

    /**
     * Refuses a write that would take a server past the disk limit it was given.
     *
     * <p>The limit is a promise the panel makes on the dashboard ("of 30 GiB"), and a promise that is only
     * displayed is a lie. It is checked where something is about to be written, with the size the caller
     * knows: an upload, an edited file, an unpacked archive, a downloaded server jar.
     *
     * @throws CoreException {@code CONFLICT} with the numbers, so the operator can see what would not fit
     */
    public void requireDiskRoom(Instance instance, long additionalBytes, String what) throws CoreException {
        if (instance.diskMb() <= 0 || additionalBytes <= 0) {
            return;
        }
        long limit = instance.diskMb() * 1024L * 1024L;
        long used = diskBytes(instance.id());
        if (used + additionalBytes > limit) {
            throw new CoreException(CoreException.Kind.CONFLICT, what + " would put <" + instance.id()
                    + "> past its disk limit of " + instance.diskMb() + " MB: "
                    + (used / (1024 * 1024)) + " MB already used, "
                    + (additionalBytes / (1024 * 1024)) + " MB more needed");
        }
    }

    /** Forgets a cached disk figure, after something was deleted or added. */
    public void forgetDiskUsage(String id) {
        diskCache.remove(id);
    }

    /** Memory committed by the servers that are running right now, in megabytes. */
    public int runningMemoryMb() {
        int total = 0;
        for (ServerRuntime runtime : runtimes.values()) {
            if (runtime.state().isRunning()) {
                total += runtime.instance().memoryMb();
            }
        }
        return total;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        java.util.List<ServerRuntime> mine = List.copyOf(runtimes.values());
        // Ended together, not one after another. A save is the long part of a stop, and the host's window
        // belongs to all of the servers at once: three servers stopped in turn could take three times as long
        // as the container is allowed to live. A server taken over from a previous core is stopped too - it runs
        // inside this container, so the container ending ends it either way, and a SIGKILL in the middle of a
        // save is damage a panel should not cause. One that was handed on to a newer core has been released, and
        // a stop on a released runtime does nothing.
        java.util.concurrent.atomic.AtomicReference<RuntimeException> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        List<Thread> enders = new java.util.ArrayList<>();
        for (ServerRuntime runtime : mine) {
            Thread ender = new Thread(() -> {
                try {
                    if (runtime.state() != ServerState.OFFLINE) {
                        // Asked, not killed: a world that is SIGKILLed mid-write is damage a hosting panel must
                        // not cause, and the host's own Stop is meant to be the graceful one.
                        runtime.stop(SHUTDOWN_GRACE);
                    }
                    runtime.close();
                } catch (RuntimeException e) {
                    failure.compareAndSet(null, e);
                }
            }, "hydra-end-" + runtime.instance().id());
            ender.setDaemon(true);
            enders.add(ender);
            ender.start();
        }
        for (Thread ender : enders) {
            try {
                ender.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        runtimes.clear();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    private static int rank(Instance instance) {
        return instance.role() == Instance.Role.PROXY ? 0 : 1;
    }

    private Instance requireInstance(String id) throws CoreException {
        return store.get(id).orElseThrow(() -> new CoreException(CoreException.Kind.NOT_FOUND,
                "no server with id <" + id + ">"));
    }
}