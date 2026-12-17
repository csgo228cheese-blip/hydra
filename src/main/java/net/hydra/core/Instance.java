package net.hydra.core;

/**
 * One Minecraft server the core is asked to run, as the operator configured it.
 *
 * <p>An instance is pure configuration: it never holds live process state, so it can be
 * written to disk, compared and copied without touching a running server. The constructor
 * is the single gate that makes a value of this type safe to use - anything that lands in
 * a file path or in console output is validated or cleaned here, so no caller has to
 * remember to do it.
 */
public record Instance(
        String id,
        String name,
        String jar,
        String javaVersion,
        int memoryMb,
        int cpus,
        int port,
        String jvmArgs,
        String appArgs,
        Role role,
        Bind bind,
        boolean autostart,
        String description,
        String software,
        String softwareVersion,
        LaunchMode launchMode,
        String argsFile,
        String directory,
        int diskMb,
        String portNotes,
        java.util.List<Allocation> allocations) {

    /**
     * A port this server may use besides its primary one, and the operator's note about what it is for.
     *
     * <p>Pterodactyl calls these allocations and the Network screen is where they are assigned. A port is only
     * an allocation if the container owns it: the host maps the ports the container was given, the operator
     * declares them as {@code ownedPorts}, and this core hands them out - a port nothing maps is a port nobody
     * can reach, so handing one out would be a promise the core cannot keep.
     */
    public record Allocation(int port, String notes) {

        public Allocation {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("an allocation port must be within 1..65535, was " + port);
            }
            notes = notes == null ? "" : notes.trim();
            if (notes.length() > MAX_ALLOCATION_NOTES) {
                notes = notes.substring(0, MAX_ALLOCATION_NOTES);
            }
        }
    }

    /** A backend server, or the network proxy that fronts them all. */
    public enum Role {
        SERVER,
        PROXY
    }

    /** Where a server listens: only inside the container, or on every interface. */
    public enum Bind {
        LOOPBACK("127.0.0.1"),
        ALL("0.0.0.0");

        private final String address;

        Bind(String address) {
            this.address = address;
        }

        public String address() {
            return address;
        }
    }

    /** Jar names and names are printed and used as filenames; keep them printable and short. */
    private static final int MAX_NAME_LENGTH = 64;

    /** Below this a modern Minecraft server cannot boot at all, so refuse it up front. */
    private static final int MIN_MEMORY_MB = 128;

    /** The card on the panel shows it; a longer one would not fit anywhere. */
    private static final int MAX_DESCRIPTION_LENGTH = 255;

    /** A directory name is one path element; this is generously more than any real server name. */
    private static final int MAX_DIRECTORY_LENGTH = 64;

    /** The largest disk limit we accept, in megabytes: two terabytes of world. */
    private static final int MAX_DISK_MB = 2 * 1024 * 1024;

    /** What an operator can write next to a port in the Network screen; the same limit the panel itself keeps. */
    private static final int MAX_ALLOCATION_NOTES = 255;

    /** Configuration that predates the description field. */
    public Instance(String id, String name, String jar, String javaVersion, int memoryMb, int cpus, int port,
                    String jvmArgs, String appArgs, Role role, Bind bind, boolean autostart) {
        this(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart, "", "", "",
                LaunchMode.JAR, "", "", 0);
    }

    /** Configuration that predates the record of which software was installed. */
    public Instance(String id, String name, String jar, String javaVersion, int memoryMb, int cpus, int port,
                    String jvmArgs, String appArgs, Role role, Bind bind, boolean autostart, String description) {
        this(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart, description,
                "", "", LaunchMode.JAR, "", "", 0);
    }

    /** Configuration that predates the launch mode: every such server was a jar with a main class. */
    public Instance(String id, String name, String jar, String javaVersion, int memoryMb, int cpus, int port,
                    String jvmArgs, String appArgs, Role role, Bind bind, boolean autostart, String description,
                    String software, String softwareVersion) {
        this(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart, description,
                software, softwareVersion, LaunchMode.JAR, "", "", 0);
    }

    /**
     * Configuration that predates the per-instance directory: a server whose files are found by its id,
     * which is where every server the core itself creates lives.
     */
    public Instance(String id, String name, String jar, String javaVersion, int memoryMb, int cpus, int port,
                    String jvmArgs, String appArgs, Role role, Bind bind, boolean autostart, String description,
                    String software, String softwareVersion, LaunchMode launchMode, String argsFile) {
        this(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart, description,
                software, softwareVersion, launchMode, argsFile, "", 0);
    }

    /** Configuration that predates the disk limit. */
    public Instance(String id, String name, String jar, String javaVersion, int memoryMb, int cpus, int port,
                    String jvmArgs, String appArgs, Role role, Bind bind, boolean autostart, String description,
                    String software, String softwareVersion, LaunchMode launchMode, String argsFile,
                    String directory) {
        this(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart, description,
                software, softwareVersion, launchMode, argsFile, directory, 0);
    }

    /** Configuration that predates port allocations: every server had exactly one port. */
    public Instance(String id, String name, String jar, String javaVersion, int memoryMb, int cpus, int port,
                    String jvmArgs, String appArgs, Role role, Bind bind, boolean autostart, String description,
                    String software, String softwareVersion, LaunchMode launchMode, String argsFile,
                    String directory, int diskMb) {
        this(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart, description,
                software, softwareVersion, launchMode, argsFile, directory, diskMb, "", java.util.List.of());
    }

    public Instance {
        name = sanitiseName(name, id);
        jar = validateJar(jar);
        software = software == null ? "" : software.trim().toLowerCase(java.util.Locale.ROOT);
        softwareVersion = softwareVersion == null ? "" : softwareVersion.trim();
        javaVersion = javaVersion == null || javaVersion.isBlank() ? "21" : javaVersion.trim();
        jvmArgs = jvmArgs == null ? "" : jvmArgs;
        appArgs = appArgs == null ? "" : appArgs;
        description = description == null ? "" : description.trim();
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            description = description.substring(0, MAX_DESCRIPTION_LENGTH);
        }
        role = role == null ? Role.SERVER : role;
        launchMode = launchMode == null ? LaunchMode.JAR : launchMode;
        argsFile = argsFile == null ? "" : argsFile.trim();
        directory = validateDirectory(directory, id);
        bind = bind == null ? defaultBindFor(role) : bind;
        if (memoryMb < MIN_MEMORY_MB) {
            throw new IllegalArgumentException("memoryMb must be at least " + MIN_MEMORY_MB + ", was " + memoryMb);
        }
        if (cpus < 1) {
            throw new IllegalArgumentException("cpus must be at least 1, was " + cpus);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be within 1..65535, was " + port);
        }
        if (diskMb < 0) {
            throw new IllegalArgumentException("a disk limit must be zero (unlimited) or more, was " + diskMb);
        }
        if (diskMb > MAX_DISK_MB) {
            throw new IllegalArgumentException("a disk limit may not be more than " + MAX_DISK_MB + " MB, was "
                    + diskMb);
        }
        portNotes = clean(portNotes);
        allocations = normaliseAllocations(allocations, port);
    }

    /**
     * The extra ports of this server, with the primary's port left out.
     *
     * <p>A port is an allocation of this server once: one that repeats, and one that is already the primary, are
     * entries that disagree with the rest of the record and are dropped rather than costing the operator a server
     * that will not load. Everything the core itself writes has already been checked.
     */
    private static java.util.List<Allocation> normaliseAllocations(java.util.List<Allocation> allocations,
                                                                   int primaryPort) {
        if (allocations == null || allocations.isEmpty()) {
            return java.util.List.of();
        }
        java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
        java.util.ArrayList<Allocation> kept = new java.util.ArrayList<>(allocations.size());
        for (Allocation allocation : allocations) {
            if (allocation == null || allocation.port() == primaryPort || !seen.add(allocation.port())) {
                continue;
            }
            kept.add(allocation);
        }
        return java.util.List.copyOf(kept);
    }

    private static String clean(String notes) {
        String trimmed = notes == null ? "" : notes.trim();
        return trimmed.length() > MAX_ALLOCATION_NOTES ? trimmed.substring(0, MAX_ALLOCATION_NOTES) : trimmed;
    }

    /** A backend server reachable only through the proxy. */
    public static Instance server(String id, int port) {
        return new Instance(id, "Server " + id, "server.jar", "21", 1024, 1, port, "", "",
                Role.SERVER, Bind.LOOPBACK, false);
    }

    /** The proxy itself: it owns the public port, so it must be reachable. */
    public static Instance proxy(String id, int port) {
        return new Instance(id, "Proxy", "velocity.jar", "21", 512, 1, port, "", "",
                Role.PROXY, Bind.ALL, true);
    }

    private static Bind defaultBindFor(Role role) {
        return role == Role.PROXY ? Bind.ALL : Bind.LOOPBACK;
    }

    /**
     * Strips everything that could break a line of console output or a generated file,
     * then falls back to the id when nothing printable is left.
     */
    private static String sanitiseName(String name, String id) {
        String fallback = id == null || id.isBlank() ? "server" : id;
        if (name == null) {
            return fallback;
        }
        StringBuilder cleaned = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isISOControl(c)) {
                cleaned.append(c);
            }
        }
        String trimmed = cleaned.toString().trim();
        if (trimmed.isEmpty()) {
            return fallback;
        }
        return trimmed.length() > MAX_NAME_LENGTH ? trimmed.substring(0, MAX_NAME_LENGTH) : trimmed;
    }

    /**
     * The jar is resolved inside the instance directory, so a separator here would let
     * an instance point at any file on the host.
     */
    private static String validateJar(String jar) {
        if (jar == null || jar.isBlank()) {
            throw new IllegalArgumentException("jar must name a file inside the server directory");
        }
        String trimmed = jar.trim();
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("jar must not contain a path separator: <" + jar + ">");
        }
        if (trimmed.equals(".") || trimmed.equals("..")) {
            throw new IllegalArgumentException("jar must name a file, not a directory: <" + jar + ">");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException("jar must not contain control characters");
            }
        }
        return trimmed;
    }

    /**
     * The folder a server's files live in, inside the instances directory.
     *
     * <p>Usually the id, because a server the core created is named by it. It is a separate value for
     * one reason: servers that existed before this core did keep the folder name their previous
     * orchestrator gave them, and renaming somebody's world folder to make a record tidier is not a
     * trade this core makes. The value is one path element and nothing else, so it cannot escape
     * the instances directory.
     */
    private static String validateDirectory(String directory, String id) {
        String fallback = id == null ? "" : id;
        if (directory == null || directory.isBlank()) {
            return fallback;
        }
        String trimmed = directory.trim();
        if (trimmed.equals(".") || trimmed.equals("..")) {
            throw new IllegalArgumentException("directory must name a folder, not a relative path: <" + directory + ">");
        }
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("directory must be one folder name: <" + directory + ">");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException("directory must not contain control characters");
            }
        }
        if (trimmed.length() > MAX_DIRECTORY_LENGTH) {
            throw new IllegalArgumentException("directory is longer than " + MAX_DIRECTORY_LENGTH + " characters");
        }
        return trimmed;
    }

    public Instance withMemoryMb(int newMemoryMb) {
        return new Instance(id, name, jar, javaVersion, newMemoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withPort(int newPort) {
        // A port that was one of the extra allocations becomes the primary one, so it stops being an extra: the
        // same port cannot be both, and the record would otherwise disagree with itself.
        java.util.List<Allocation> kept = allocations.stream().filter(a -> a.port() != newPort).toList();
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, newPort, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, kept);
    }

    public Instance withBind(Bind newBind) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, newBind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withAutostart(boolean newAutostart) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, newAutostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withName(String newName) {
        return new Instance(id, newName, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withDescription(String newDescription) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                newDescription, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withJar(String newJar) {
        return new Instance(id, name, newJar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withJavaVersion(String newJavaVersion) {
        return new Instance(id, name, jar, newJavaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withCpus(int newCpus) {
        return new Instance(id, name, jar, javaVersion, memoryMb, newCpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withJvmArgs(String newJvmArgs) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, newJvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withAppArgs(String newAppArgs) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, newAppArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    public Instance withRole(Role newRole) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, newRole, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    /** Records how this server is started, which the installer for Forge and NeoForge decides. */
    public Instance withLaunch(LaunchMode newLaunchMode, String newArgsFile) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind,
                autostart, description, software, softwareVersion, newLaunchMode, newArgsFile, directory, diskMb,
                portNotes, allocations);
    }

    /** Remembers which software was installed, so a reinstall knows what to fetch again. */
    public Instance withSoftware(String newSoftware, String newVersion) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, newSoftware, newVersion, launchMode, argsFile, directory, diskMb, portNotes, allocations);
    }

    /** Points the server at its own folder, which is how a server that predates this core keeps its files. */
    public Instance withDirectory(String newDirectory) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, newDirectory, diskMb, portNotes,
                allocations);
    }

    /** Sets the disk limit in megabytes; zero means no limit. */
    public Instance withDiskMb(int newDiskMb) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, newDiskMb, portNotes,
                allocations);
    }

    /** Sets the operator's note on the primary allocation. */
    public Instance withPortNotes(String newPortNotes) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, newPortNotes,
                allocations);
    }

    /** The same server with its extra ports replaced wholesale. */
    public Instance withAllocations(String newPortNotes, java.util.List<Allocation> newAllocations) {
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, port, jvmArgs, appArgs, role, bind, autostart,
                description, software, softwareVersion, launchMode, argsFile, directory, diskMb, newPortNotes,
                newAllocations);
    }

    /**
     * One more port this server may use.
     *
     * <p>Asking for a port it already has is not an error but an update of the note, so the Network screen's
     * calls are idempotent in the way the interface expects.
     */
    public Instance withAllocation(int allocationPort, String notes) {
        if (allocationPort == port) {
            return withPortNotes(notes);
        }
        for (Allocation existing : allocations) {
            if (existing.port() == allocationPort) {
                return withAllocationNotes(allocationPort, notes);
            }
        }
        java.util.ArrayList<Allocation> next = new java.util.ArrayList<>(allocations);
        next.add(new Allocation(allocationPort, notes));
        return withAllocations(portNotes, next);
    }

    /** Rewrites the note on one of the ports this server has; the port itself does not change. */
    public Instance withAllocationNotes(int allocationPort, String notes) {
        if (allocationPort == port) {
            return withPortNotes(notes);
        }
        java.util.ArrayList<Allocation> next = new java.util.ArrayList<>(allocations.size());
        boolean found = false;
        for (Allocation existing : allocations) {
            if (existing.port() == allocationPort) {
                next.add(new Allocation(allocationPort, notes));
                found = true;
            } else {
                next.add(existing);
            }
        }
        if (!found) {
            throw new IllegalArgumentException("server <" + id + "> has no allocation on port " + allocationPort);
        }
        return withAllocations(portNotes, next);
    }

    /** Gives up an extra port. The primary one is not this server's to drop: something has to face the world. */
    public Instance withoutAllocation(int allocationPort) {
        if (allocationPort == port) {
            throw new IllegalArgumentException("the primary allocation of server <" + id + "> cannot be removed");
        }
        java.util.ArrayList<Allocation> next = new java.util.ArrayList<>(allocations.size());
        boolean found = false;
        for (Allocation existing : allocations) {
            if (existing.port() == allocationPort) {
                found = true;
            } else {
                next.add(existing);
            }
        }
        if (!found) {
            throw new IllegalArgumentException("server <" + id + "> has no allocation on port " + allocationPort);
        }
        return withAllocations(portNotes, next);
    }

    /**
     * Makes one of this server's ports its primary one.
     *
     * <p>The old primary stays allocated to the server, with its note, exactly as the Network screen shows it:
     * the port does not disappear, it just stops being the one that faces the world.
     */
    public Instance withPrimaryAllocation(int allocationPort) {
        if (allocationPort == port) {
            return this;
        }
        Allocation chosen = null;
        java.util.ArrayList<Allocation> next = new java.util.ArrayList<>(allocations.size());
        for (Allocation existing : allocations) {
            if (existing.port() == allocationPort) {
                chosen = existing;
            } else {
                next.add(existing);
            }
        }
        if (chosen == null) {
            throw new IllegalArgumentException("server <" + id + "> has no allocation on port " + allocationPort);
        }
        next.add(new Allocation(port, portNotes));
        return new Instance(id, name, jar, javaVersion, memoryMb, cpus, allocationPort, jvmArgs, appArgs, role, bind,
                autostart, description, software, softwareVersion, launchMode, argsFile, directory, diskMb,
                chosen.notes(), next);
    }
}