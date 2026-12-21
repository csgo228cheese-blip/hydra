package net.hydra.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The files of one server, seen through the panel's file manager.
 *
 * <p>Everything here assumes the request path is hostile. A path that climbs out of the server's
 * directory, a symlink that points at {@code /etc/shadow}, a zip whose entries are named
 * {@code ../../..} - each is refused rather than resolved, and refused with a readable reason
 * instead of an exception the panel cannot explain.
 *
 * <p>For the same reason an archive is never unpacked by trusting its own names: every entry is
 * resolved inside the destination and anything that lands outside, or that asks to be created as a
 * link, is dropped.
 */
public final class InstanceFiles {

    /** The panel's editor refuses more than this; so do we, before loading it into memory. */
    public static final long MAX_EDIT_BYTES = 4L * 1024 * 1024;

    /** A directory listing larger than this is not something a person is reading in a browser. */
    private static final int MAX_LISTING = 20_000;

    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry("jar", "application/java-archive"),
            Map.entry("zip", "application/zip"),
            Map.entry("gz", "application/gzip"),
            Map.entry("tgz", "application/gzip"),
            Map.entry("tar", "application/x-tar"),
            Map.entry("bz2", "application/x-bzip2"),
            Map.entry("rar", "application/vnd.rar"),
            Map.entry("7z", "application/x-7z-compressed"),
            Map.entry("txt", "text/plain"),
            Map.entry("log", "text/plain"),
            Map.entry("md", "text/markdown"),
            Map.entry("json", "application/json"),
            Map.entry("yml", "text/yaml"),
            Map.entry("yaml", "text/yaml"),
            Map.entry("toml", "text/plain"),
            Map.entry("properties", "text/plain"),
            Map.entry("conf", "text/plain"),
            Map.entry("cfg", "text/plain"),
            Map.entry("sh", "application/x-sh"),
            Map.entry("html", "text/html"),
            Map.entry("css", "text/css"),
            Map.entry("js", "application/javascript"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"),
            Map.entry("ico", "image/x-icon"),
            Map.entry("svg", "image/svg+xml"),
            Map.entry("dat", "application/octet-stream"),
            Map.entry("mca", "application/octet-stream"));

    public enum Kind {
        FILE,
        DIRECTORY,
        SYMLINK,
        OTHER
    }

    /** One entry, in the shape the panel's own file transformer reads. */
    public record Entry(String name, String path, Kind kind, long size, long createdAtMillis, long modifiedAtMillis,
                        String mode, String modeBits, String mimeType) {

        public boolean isFile() {
            return kind == Kind.FILE;
        }

        public String kindName() {
            return kind == Kind.DIRECTORY ? "directory" : "file";
        }
    }

    private final Path root;

    public InstanceFiles(Path instanceDirectory) {
        this.root = instanceDirectory.toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    /** The entries of a directory: directories first, then files, each alphabetically. */
    public List<Entry> list(String directory) throws IOException {
        Path target = resolveDirectory(directory);
        List<Entry> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(target)) {
            for (Path child : stream) {
                if (entries.size() >= MAX_LISTING) {
                    throw new IOException("this directory holds more than " + MAX_LISTING + " entries");
                }
                entries.add(describe(child, child.getFileName().toString()));
            }
        }
        entries.sort(Comparator
                .comparing((Entry entry) -> entry.kind() == Kind.DIRECTORY ? 0 : 1)
                .thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    /** The text of one file, refused when it is too large to be edited in a browser. */
    public String readText(String file) throws IOException {
        return readText(file, TextEncoding.DEFAULT);
    }

    /**
     * The text of one file, decoded from the character set it was written in.
     *
     * @throws TextEncoding.EncodingException when the bytes are not text in that character set, which is how a
     *                                        legacy config opened as UTF-8 is reported instead of shown as
     *                                        mojibake
     */
    public String readText(String file, TextEncoding encoding) throws IOException {
        Path target = resolveFile(file);
        long size = Files.size(target);
        if (size > MAX_EDIT_BYTES) {
            throw new IOException("this file is " + size + " bytes; the editor opens at most "
                    + MAX_EDIT_BYTES + " bytes");
        }
        return encoding.decode(Files.readAllBytes(target));
    }

    public void writeText(String file, String content) throws IOException {
        writeText(file, content, TextEncoding.DEFAULT);
    }

    /** Stores text in the character set the editor chose, refusing characters that set cannot hold. */
    public void writeText(String file, String content, TextEncoding encoding) throws IOException {
        writeBytes(file, encoding.encode(content));
    }

    /** Stores bytes as they are: the editor has already encoded them, and a second pass would change them. */
    public void writeBytes(String file, byte[] content) throws IOException {
        Path target = resolveForWrite(file);
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Files.write(target, content);
    }

    /**
     * Where an uploaded file with this name must land. The name comes from a browser, so it is
     * forced to a single segment, and an existing link is never replaced through.
     */
    public Path resolveForUpload(String directory, String name) throws IOException {
        Path parent = resolveDirectory(directory);
        Path target = parent.resolve(singleSegment(name)).normalize();
        requireInsideRoot(target);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("a file with that name is a link; the panel does not write through links");
        }
        return target;
    }

    /**
     * Resolves a path that is about to be created or replaced: the entry may not exist yet, but no
     * part of the path may lead through a link, or a write could land on the host's filesystem.
     */
    private Path resolveForWrite(String path) throws IOException {
        String clean = cleanRelative(path);
        if (clean.isEmpty()) {
            throw new IOException("a file name is required");
        }
        Path target = root.resolve(clean).normalize();
        requireInsideRoot(target);
        Path current = root;
        for (Path segment : root.relativize(target)) {
            current = current.resolve(segment);
            if (current.equals(target)) {
                break;
            }
            if (Files.isSymbolicLink(current)) {
                throw new IOException("a directory on this path is a link; the panel does not write through links");
            }
        }
        if (Files.isSymbolicLink(target)) {
            throw new IOException("this entry is a link; the panel does not write through links");
        }
        return target;
    }

    /** Creates one directory directly inside {@code parent}. */
    public Entry createDirectory(String parent, String name) throws IOException {
        Path directory = resolveDirectory(parent);
        String clean = singleSegment(name);
        Path target = directory.resolve(clean);
        requireInsideRoot(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(clean + " already exists");
        }
        Files.createDirectory(target);
        return describe(target, clean);
    }

    public void rename(String parent, String from, String to) throws IOException {
        Path directory = resolveDirectory(parent);
        Path source = childOf(directory, from);
        Path destination = directory.resolve(singleSegment(to)).normalize();
        requireInsideRoot(destination);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(to + " already exists");
        }
        Files.move(source, destination);
    }

    /**
     * Copies one entry next to itself, the way the panel's copy action does: {@code world} becomes
     * {@code world copy}, {@code server.jar} becomes {@code server.jar copy.jar}.
     */
    public Entry copy(String location) throws IOException {
        Path source = resolveAny(location);
        requireInsideRoot(source);
        Path parent = source.getParent();
        String name = source.getFileName().toString();
        Path destination = uniqueCopyName(parent, name);
        copyRecursively(source, destination);
        return describe(destination, destination.getFileName().toString());
    }

    /** Deletes files or directories inside {@code parent}. The server directory itself is not one of them. */
    public void delete(String parent, List<String> names) throws IOException {
        if (names == null || names.isEmpty()) {
            throw new IOException("nothing was selected");
        }
        Path directory = resolveDirectory(parent);
        for (String name : names) {
            Path target = childOf(directory, name);
            requireInsideRoot(target);
            if (target.equals(root)) {
                throw new IOException("the server's own directory cannot be deleted from here");
            }
            // A link is removed as a link: deleting it must never touch what it points at.
            FileTree.deleteRecursively(target);
        }
    }

    /** Zips the selected entries into one archive next to them. */
    public Entry compress(String parent, List<String> names) throws IOException {
        if (names == null || names.isEmpty()) {
            throw new IOException("nothing was selected");
        }
        Path directory = resolveDirectory(parent);
        List<Path> sources = new ArrayList<>();
        for (String name : names) {
            Path target = childOf(directory, name);
            requireInsideRoot(target);
            sources.add(target);
        }
        String archiveName = sources.size() == 1
                ? sources.get(0).getFileName() + ".zip"
                : "archive-" + Instant.now().toEpochMilli() + ".zip";
        Path archive = directory.resolve(archiveName);
        requireInsideRoot(archive);
        try (OutputStream out = Files.newOutputStream(archive); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Path source : sources) {
                addToZip(zip, source, "");
            }
        }
        return describe(archive, archiveName);
    }

    /** Unpacks an archive inside the directory it sits in. Entries that would escape are dropped. */
    public void decompress(String parent, String file) throws IOException {
        Path directory = resolveDirectory(parent);
        Path archive = childOf(directory, file);
        if (Files.isSymbolicLink(archive)) {
            throw new IOException("a link is not an archive");
        }
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(file + " is not a file");
        }
        try (InputStream in = Files.newInputStream(archive); ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                Path target = directory.resolve(entry.getName()).normalize();
                if (!target.startsWith(directory)) {
                    throw new IOException("the archive contains an entry that would be written outside the"
                            + " server directory: " + entry.getName());
                }
                if (target.equals(directory)) {
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Applies an octal mode where the filesystem has one; elsewhere it is accepted and ignored. */
    public void chmod(String parent, String name, String mode) throws IOException {
        String clean = mode == null ? "" : mode.trim();
        if (!clean.matches("[0-7]{3,4}")) {
            throw new IOException("a mode looks like 644 or 0755, not <" + mode + ">");
        }
        Path target = childOf(resolveDirectory(parent), name);
        requireInsideRoot(target);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("a link's permissions are not changed from here");
        }
        try {
            int bits = Integer.parseInt(clean, 8);
            Files.setPosixFilePermissions(target, fromBits(bits));
        } catch (UnsupportedOperationException e) {
            // Windows: there is no POSIX mode to set, and pretending otherwise would be a lie.
        }
    }

    private static Set<PosixFilePermission> fromBits(int bits) {
        Set<PosixFilePermission> permissions = new LinkedHashSet<>();
        PosixFilePermission[] ordered = {
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE};
        for (int i = 0; i < ordered.length; i++) {
            if ((bits & (1 << (8 - i))) != 0) {
                permissions.add(ordered[i]);
            }
        }
        return permissions;
    }

    private Path uniqueCopyName(Path parent, String name) {
        String base = name;
        String extension = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            extension = name.substring(dot);
        }
        for (int attempt = 1; attempt <= 50; attempt++) {
            String candidate = attempt == 1 ? base + " copy" + extension
                    : base + " copy (" + attempt + ")" + extension;
            Path path = parent.resolve(candidate);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return path;
            }
        }
        throw new IllegalStateException("too many copies of " + name);
    }

    private void copyRecursively(Path source, Path destination) throws IOException {
        if (Files.isSymbolicLink(source)) {
            throw new IOException("links are not copied");
        }
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(destination);
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(source)) {
                for (Path child : stream) {
                    copyRecursively(child, destination.resolve(child.getFileName().toString()));
                }
            }
            return;
        }
        Files.copy(source, destination);
    }

    private void addToZip(ZipOutputStream zip, Path source, String prefix) throws IOException {
        if (Files.isSymbolicLink(source)) {
            return;
        }
        String name = prefix + source.getFileName();
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            zip.putNextEntry(new ZipEntry(name + "/"));
            zip.closeEntry();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(source)) {
                for (Path child : stream) {
                    addToZip(zip, child, name + "/");
                }
            }
            return;
        }
        zip.putNextEntry(new ZipEntry(name));
        Files.copy(source, zip);
        zip.closeEntry();
    }

    // ---------------------------------------------------------------- path resolution

    /** Resolves a directory path inside the server, refusing anything else. */
    public Path resolveDirectory(String directory) throws IOException {
        Path target = resolveAny(directory);
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(directory + " is not a directory");
        }
        return target;
    }

    /** Resolves a regular file inside the server, refusing links and directories. */
    public Path resolveFile(String file) throws IOException {
        Path target = resolveAny(file);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("this entry is a link; the panel does not read through links");
        }
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(file + " is a directory");
        }
        return target;
    }

    /** Resolves any existing entry inside the server. */
    public Path resolveAny(String path) throws IOException {
        String clean = cleanRelative(path);
        Path target = (clean.isEmpty() ? root : root.resolve(clean)).normalize();
        requireInsideRoot(target);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("no such file: " + (path == null || path.isBlank() ? "/" : path));
        }
        return target;
    }

    /**
     * Turns a request path into a relative one, or refuses it.
     *
     * <p>{@code ..} is rejected outright rather than resolved: a path that tries to leave is a
     * request to leave, whether or not it succeeds.
     */
    static String cleanRelative(String path) throws IOException {
        if (path == null) {
            return "";
        }
        // Before trimming: a null byte is a request we refuse, not whitespace we tidy away.
        if (path.indexOf('\u0000') >= 0) {
            throw new IOException("the path contains a null byte");
        }
        if (path.isBlank() || "/".equals(path.trim())) {
            return "";
        }
        String candidate = path.trim().replace('\\', '/');
        StringBuilder cleaned = new StringBuilder();
        for (String segment : candidate.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                throw new IOException("the path tries to leave the server directory");
            }
            if (cleaned.length() > 0) {
                cleaned.append('/');
            }
            cleaned.append(segment);
        }
        return cleaned.toString();
    }

    private static String singleSegment(String name) throws IOException {
        String raw = name == null ? "" : name;
        if (raw.indexOf('\u0000') >= 0) {
            throw new IOException("a name must be a single directory entry, not <" + name + ">");
        }
        String clean = raw.trim().replace('\\', '/');
        if (clean.isEmpty() || clean.contains("/") || clean.contains("..")) {
            throw new IOException("a name must be a single directory entry, not <" + name + ">");
        }
        return clean;
    }

    private Path childOf(Path directory, String name) throws IOException {
        Path target = directory.resolve(singleSegment(name)).normalize();
        requireInsideRoot(target);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("no such entry: " + name);
        }
        return target;
    }

    private void requireInsideRoot(Path target) throws IOException {
        if (!target.equals(root) && !target.startsWith(root)) {
            throw new IOException("that path is outside the server directory");
        }
    }

    private Entry describe(Path path, String name) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Kind kind = attributes.isSymbolicLink() ? Kind.SYMLINK
                : attributes.isDirectory() ? Kind.DIRECTORY
                : attributes.isRegularFile() ? Kind.FILE : Kind.OTHER;
        String mode = modeString(kind, path);
        return new Entry(name, "/" + root.relativize(path).toString().replace('\\', '/'), kind,
                attributes.isDirectory() ? 4096L : attributes.size(),
                attributes.creationTime().toMillis(), attributes.lastModifiedTime().toMillis(),
                mode, modeBits(mode), mimeType(name, kind));
    }

    private static final List<PosixFilePermission> PERMISSION_ORDER = List.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);

    private static final String PERMISSION_LETTERS = "rwxrwxrwx";

    private static String modeString(Kind kind, Path path) {
        char type = kind == Kind.DIRECTORY ? 'd' : kind == Kind.SYMLINK ? 'l' : '-';
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            StringBuilder mode = new StringBuilder().append(type);
            for (int i = 0; i < PERMISSION_ORDER.size(); i++) {
                mode.append(permissions.contains(PERMISSION_ORDER.get(i)) ? PERMISSION_LETTERS.charAt(i) : '-');
            }
            return mode.toString();
        } catch (UnsupportedOperationException | IOException e) {
            // No POSIX permissions here: report what the panel would show for a normal file.
            return kind == Kind.DIRECTORY ? "drwxr-xr-x" : "-rw-r--r--";
        }
    }

    private static String modeBits(String mode) {
        StringBuilder bits = new StringBuilder();
        for (int group = 0; group < 3; group++) {
            int value = 0;
            String slice = mode.substring(1 + group * 3, Math.min(4 + group * 3, mode.length()));
            if (slice.length() >= 1 && slice.charAt(0) != '-') {
                value += 4;
            }
            if (slice.length() >= 2 && slice.charAt(1) != '-') {
                value += 2;
            }
            if (slice.length() >= 3 && slice.charAt(2) != '-') {
                value += 1;
            }
            bits.append(value);
        }
        return bits.toString();
    }

    /** The type the panel uses to decide whether a file can be edited or unpacked. */
    static String mimeType(String name, Kind kind) {
        if (kind == Kind.DIRECTORY) {
            return "inode/directory";
        }
        if (kind == Kind.SYMLINK) {
            return "inode/symlink";
        }
        return MIME_TYPES.getOrDefault(extensionOf(name), "application/octet-stream");
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** True when the name looks like an archive this class can unpack. */
    public static boolean isZipArchive(String name) {
        return "zip".equals(extensionOf(name));
    }
}
