package net.hydra.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Backups of one server, kept as zip archives outside the server's own directory.
 *
 * <p>Outside on purpose: a backup inside the directory it backs up is a backup that a restore can
 * overwrite, and one that a delete of the server would take with it.
 *
 * <p>Restoring refuses any archive entry that would land outside the server - the same rule the file
 * manager's unpacking follows, and for the same reason.
 */
public final class Backups {

    /** One archive, as the panel's backup screen shows it. */
    public record Backup(String uuid, String instanceId, String name, List<String> ignoredFiles, boolean locked,
                         boolean successful, String checksum, long bytes, long createdAtMillis,
                         Long completedAtMillis, String failureReason) {

        public Backup {
            ignoredFiles = ignoredFiles == null ? List.of() : List.copyOf(ignoredFiles);
        }

        public boolean isComplete() {
            return completedAtMillis != null && successful;
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_BACKUPS_PER_SERVER = 200;

    private final Path root;

    public Backups(Path backupRoot) {
        this.root = Objects.requireNonNull(backupRoot, "backupRoot").toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** Every backup of one server, newest first. */
    public List<Backup> list(String instanceId) throws IOException {
        Path directory = directoryOf(instanceId);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        List<Backup> backups = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.json")) {
            for (Path manifest : stream) {
                readManifest(manifest).ifPresent(backups::add);
            }
        }
        backups.sort(Comparator.comparingLong(Backup::createdAtMillis).reversed());
        return backups;
    }

    public Optional<Backup> find(String instanceId, String uuid) throws IOException {
        return Optional.ofNullable(manifestFor(instanceId, uuid))
                .filter(Files::isRegularFile)
                .flatMap(this::readManifest);
    }

    /** The archive itself, for a download. */
    public Path archiveOf(String instanceId, String uuid) throws IOException {
        Backup backup = find(instanceId, uuid).orElseThrow(
                () -> new IOException("no backup called <" + uuid + "> exists for this server"));
        return archivePath(instanceId, uuid);
    }

    /**
     * Zips the server's directory. Called from a background thread by the panel, because a world can
     * take a while and an HTTP request must not wait for it.
     */
    public Backup create(String instanceId, Path serverDirectory, String name, String ignoredFiles, boolean locked)
            throws IOException {
        Objects.requireNonNull(serverDirectory, "serverDirectory");
        if (!Files.isDirectory(serverDirectory)) {
            throw new IOException("the server's directory does not exist");
        }
        if (list(instanceId).size() >= MAX_BACKUPS_PER_SERVER) {
            throw new IOException("this server already has " + MAX_BACKUPS_PER_SERVER
                    + " backups; delete one before making another");
        }
        String uuid = newId();
        Path directory = directoryOf(instanceId);
        Files.createDirectories(directory);
        Path archive = archivePath(instanceId, uuid);
        List<String> ignored = parseIgnored(ignoredFiles);
        String backupName = name == null || name.isBlank() ? "backup-" + uuid : name.trim();
        long createdAt = System.currentTimeMillis();

        Backup pending = new Backup(uuid, instanceId, backupName, ignored, locked, false, "", 0L, createdAt, null, null);
        writeManifest(instanceId, pending);

        try {
            zip(serverDirectory, archive, ignored);
            String checksum = Downloader.digest(archive, "SHA-256");
            Backup complete = new Backup(uuid, instanceId, backupName, ignored, locked, true, checksum,
                    Files.size(archive), createdAt, System.currentTimeMillis(), null);
            writeManifest(instanceId, complete);
            return complete;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(archive);
            Backup failed = new Backup(uuid, instanceId, backupName, ignored, locked, false, "", 0L, createdAt,
                    System.currentTimeMillis(), e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            writeManifest(instanceId, failed);
            throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
        }
    }

    /** Deletes an archive. A locked backup is kept until it is unlocked. */
    public void delete(String instanceId, String uuid) throws IOException {
        Backup backup = find(instanceId, uuid).orElseThrow(
                () -> new IOException("no backup called <" + uuid + "> exists for this server"));
        if (backup.locked()) {
            throw new IOException("this backup is locked; unlock it before deleting it");
        }
        Files.deleteIfExists(archivePath(instanceId, uuid));
        Files.deleteIfExists(manifestFor(instanceId, uuid));
    }

    public Backup setLocked(String instanceId, String uuid, boolean locked) throws IOException {
        Backup backup = find(instanceId, uuid).orElseThrow(
                () -> new IOException("no backup called <" + uuid + "> exists for this server"));
        Backup updated = new Backup(backup.uuid(), backup.instanceId(), backup.name(), backup.ignoredFiles(), locked,
                backup.successful(), backup.checksum(), backup.bytes(), backup.createdAtMillis(),
                backup.completedAtMillis(), backup.failureReason());
        writeManifest(instanceId, updated);
        return updated;
    }

    /** Unpacks an archive over the server's directory, refusing anything that would land outside it. */
    public int restore(String instanceId, String uuid, Path serverDirectory) throws IOException {
        Backup backup = find(instanceId, uuid).orElseThrow(
                () -> new IOException("no backup called <" + uuid + "> exists for this server"));
        if (!backup.successful()) {
            throw new IOException("that backup did not complete, so there is nothing to restore");
        }
        Path archive = archivePath(instanceId, uuid);
        if (!Files.isRegularFile(archive)) {
            throw new IOException("the archive for that backup is missing");
        }
        Path target = serverDirectory.toAbsolutePath().normalize();
        Files.createDirectories(target);
        int restored = 0;
        try (InputStream in = Files.newInputStream(archive); ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path destination = target.resolve(entry.getName()).normalize();
                if (!destination.startsWith(target)) {
                    throw new IOException("the archive contains an entry that would be written outside the server: "
                            + entry.getName());
                }
                if (destination.equals(target)) {
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }
                if (destination.getParent() != null) {
                    Files.createDirectories(destination.getParent());
                }
                Files.copy(zip, destination, StandardCopyOption.REPLACE_EXISTING);
                restored++;
            }
        }
        return restored;
    }

    /**
     * The server ids that still have backups here.
     *
     * <p>Deleting a server does not delete its backups by default, because a backup is a copy of somebody's
     * world and the server around it no longer exists to take another one. What that leaves is a folder whose
     * server is gone - this is how the panel finds those and offers to finish the job.
     */
    public List<String> idsWithBackups() throws IOException {
        if (!java.nio.file.Files.isDirectory(root())) {
            return List.of();
        }
        try (var entries = java.nio.file.Files.list(root())) {
            return entries.filter(java.nio.file.Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .sorted()
                    .toList();
        }
    }

    /** Bytes of one server's backups, so "delete them too" can say what it is about to remove. */
    public long sizeOf(String instanceId) {
        try {
            return FileTree.size(root().resolve(instanceId));
        } catch (IOException e) {
            return 0L;
        }
    }

    /** Removes every backup of one server, called when the operator asks for that too. */
    public void deleteAll(String instanceId) throws IOException {
        Path directory = directoryOf(instanceId);
        if (Files.isDirectory(directory)) {
            FileTree.deleteRecursively(directory);
        }
    }

    // ------------------------------------------------------------------ internals

    /** The panel accepts a string of patterns; {@code *} matches any suffix. */
    static List<String> parseIgnored(String ignoredFiles) {
        if (ignoredFiles == null || ignoredFiles.isBlank()) {
            return List.of();
        }
        List<String> patterns = new ArrayList<>();
        for (String part : ignoredFiles.split("[,\\s]+")) {
            String clean = part.trim();
            if (!clean.isEmpty() && !clean.contains("..")) {
                patterns.add(clean);
            }
        }
        return patterns;
    }

    private static boolean isIgnored(String relative, List<String> patterns) {
        String name = relative.replace('\\', '/');
        String simpleName = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
        for (String pattern : patterns) {
            String clean = pattern.endsWith("/") ? pattern.substring(0, pattern.length() - 1) : pattern;
            if (clean.startsWith("*.")) {
                if (simpleName.toLowerCase(Locale.ROOT).endsWith(clean.substring(1).toLowerCase(Locale.ROOT))) {
                    return true;
                }
            } else if (clean.endsWith("*")) {
                if (simpleName.toLowerCase(Locale.ROOT).startsWith(clean.substring(0, clean.length() - 1)
                        .toLowerCase(Locale.ROOT))) {
                    return true;
                }
            } else if (name.equals(clean) || simpleName.equals(clean)) {
                return true;
            }
        }
        return false;
    }

    private void zip(Path source, Path archive, List<String> ignored) throws IOException {
        try (OutputStream out = Files.newOutputStream(archive);
             ZipOutputStream zip = new ZipOutputStream(out)) {
            zipDirectory(source, source, zip, ignored);
        }
    }

    private void zipDirectory(Path base, Path current, ZipOutputStream zip, List<String> ignored) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(current)) {
            for (Path child : stream) {
                String relative = base.relativize(child).toString().replace('\\', '/');
                if (isIgnored(relative, ignored)) {
                    continue;
                }
                // A link is recorded as a link would be, which is to say not at all: a backup must not
                // be able to capture a file from outside the server.
                if (Files.isSymbolicLink(child)) {
                    continue;
                }
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    zip.putNextEntry(new ZipEntry(relative + "/"));
                    zip.closeEntry();
                    zipDirectory(base, child, zip, ignored);
                    continue;
                }
                if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    zip.putNextEntry(new ZipEntry(relative));
                    Files.copy(child, zip);
                    zip.closeEntry();
                }
            }
        }
    }

    private Path directoryOf(String instanceId) {
        return root.resolve(safeSegment(instanceId));
    }

    private Path archivePath(String instanceId, String uuid) {
        return directoryOf(instanceId).resolve(safeSegment(uuid) + ".zip");
    }

    private Path manifestFor(String instanceId, String uuid) {
        return directoryOf(instanceId).resolve(safeSegment(uuid) + ".json");
    }

    private static String safeSegment(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty() || clean.contains("/") || clean.contains("\\") || clean.contains("..")) {
            throw new IllegalArgumentException("an identifier must be a plain name, was <" + value + ">");
        }
        return clean;
    }

    private void writeManifest(String instanceId, Backup backup) throws IOException {
        JsonObject object = new JsonObject();
        object.addProperty("uuid", backup.uuid());
        object.addProperty("instance", backup.instanceId());
        object.addProperty("name", backup.name());
        object.addProperty("ignored", String.join(",", backup.ignoredFiles()));
        object.addProperty("locked", backup.locked());
        object.addProperty("successful", backup.successful());
        object.addProperty("checksum", backup.checksum());
        object.addProperty("bytes", backup.bytes());
        object.addProperty("createdAt", backup.createdAtMillis());
        if (backup.completedAtMillis() != null) {
            object.addProperty("completedAt", backup.completedAtMillis());
        }
        if (backup.failureReason() != null) {
            object.addProperty("failure", backup.failureReason());
        }
        AtomicFile.write(manifestFor(instanceId, backup.uuid()), GSON.toJson(object));
    }

    private Optional<Backup> readManifest(Path manifest) {
        try {
            JsonObject object = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            return Optional.of(new Backup(
                    object.get("uuid").getAsString(),
                    object.has("instance") ? object.get("instance").getAsString() : manifest.getParent().getFileName().toString(),
                    object.has("name") ? object.get("name").getAsString() : "backup",
                    parseIgnored(object.has("ignored") ? object.get("ignored").getAsString() : ""),
                    object.has("locked") && object.get("locked").getAsBoolean(),
                    object.has("successful") && object.get("successful").getAsBoolean(),
                    object.has("checksum") ? object.get("checksum").getAsString() : "",
                    object.has("bytes") ? object.get("bytes").getAsLong() : 0L,
                    object.has("createdAt") ? object.get("createdAt").getAsLong() : 0L,
                    object.has("completedAt") ? object.get("completedAt").getAsLong() : null,
                    object.has("failure") ? object.get("failure").getAsString() : null));
        } catch (IOException | RuntimeException e) {
            // A manifest we cannot read is one backup we cannot show, never a screen that fails.
            return Optional.empty();
        }
    }

    private static String newId() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        StringBuilder id = new StringBuilder();
        for (byte b : bytes) {
            id.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return String.valueOf(Instant.now().toEpochMilli() % 100000) + "-" + id;
    }
}
