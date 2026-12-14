package net.hydra.core;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/**
 * Just enough tar to unpack a JDK.
 *
 * <p>The archives the JRE vendors publish are tar.gz on Linux and zip on Windows, and this core has to
 * unpack both on a host where it cannot install anything. Rather than depend on the {@code tar} binary
 * being present - or on a library - the format is read here: 512-byte headers, an octal size, the
 * two-block end marker. Every path is resolved and checked to stay inside the target directory, because
 * an archive is untrusted input even when it comes from a vendor.
 */
public final class TarGz {

    private static final int BLOCK = 512;
    private static final int NAME_OFFSET = 0;
    private static final int NAME_LENGTH = 100;
    private static final int SIZE_OFFSET = 124;
    private static final int SIZE_LENGTH = 12;
    private static final int MODE_OFFSET = 100;
    private static final int MODE_LENGTH = 8;
    private static final int TYPE_OFFSET = 156;
    private static final int PREFIX_OFFSET = 345;
    private static final int PREFIX_LENGTH = 155;

    private TarGz() {
    }

    /**
     * Extracts {@code archive} (a gzipped tar) into {@code target}.
     *
     * @return the single top-level directory the archive contained, when it had exactly one
     * @throws IOException when a path would land outside {@code target}
     */
    public static Path extract(Path archive, Path target) throws IOException {
        Files.createDirectories(target);
        java.util.Set<String> topLevel = new java.util.LinkedHashSet<>();
        try (InputStream raw = Files.newInputStream(archive);
             GZIPInputStream gzip = new GZIPInputStream(new BufferedInputStream(raw))) {
            byte[] header = new byte[BLOCK];
            while (true) {
                if (!readFully(gzip, header)) {
                    break;
                }
                if (isZeroBlock(header)) {
                    break;
                }
                String name = readString(header, NAME_OFFSET, NAME_LENGTH);
                String prefix = readString(header, PREFIX_OFFSET, PREFIX_LENGTH);
                long size = readOctal(header, SIZE_OFFSET, SIZE_LENGTH);
                char type = (char) header[TYPE_OFFSET];
                String full = prefix.isEmpty() ? name : prefix + "/" + name;
                if (full.isBlank()) {
                    continue;
                }
                int slash = full.indexOf('/');
                if (slash > 0) {
                    topLevel.add(full.substring(0, slash));
                } else {
                    topLevel.add(full);
                }
                Path destination = safeResolve(target, full);
                if (type == '5') {
                    Files.createDirectories(destination);
                    applyMode(destination, header);
                } else if (type == '0' || type == '\0' || type == ' ' || type == '7') {
                    Files.createDirectories(destination.getParent());
                    try (OutputStream out = Files.newOutputStream(destination)) {
                        copyExactly(gzip, out, size);
                    }
                    applyMode(destination, header);
                } else {
                    // Links and other entry types: their payload is not needed, but it still has to be read
                    // past, including the padding to the next block.
                    skipExactly(gzip, size + (BLOCK - (size % BLOCK)) % BLOCK);
                }
            }
        }
        return topLevel.size() == 1 ? target.resolve(topLevel.iterator().next()) : null;
    }

    /**
     * Restores the entry's permission bits. A JDK's {@code bin/java} is only useful if it is executable, and
     * on Linux that bit lives in the archive rather than in the file's name - a JVM unpacked without it fails
     * every start with "permission denied".
     */
    private static void applyMode(Path destination, byte[] header) {
        long mode = readOctal(header, MODE_OFFSET, MODE_LENGTH);
        if (mode == 0) {
            return;
        }
        try {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> permissions = new java.util.LinkedHashSet<>();
            if ((mode & 0400) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.OWNER_READ);
            if ((mode & 0200) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
            if ((mode & 0100) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            if ((mode & 0040) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.GROUP_READ);
            if ((mode & 0010) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE);
            if ((mode & 0004) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.OTHERS_READ);
            if ((mode & 0001) != 0) permissions.add(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE);
            if (!permissions.isEmpty()) {
                Files.setPosixFilePermissions(destination, permissions);
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            // Windows has no such bits, and a filesystem without POSIX support is not an error here.
        }
    }

    /** Resolves an archive entry inside the target, refusing anything that climbs out of it. */
    private static Path safeResolve(Path target, String entry) throws IOException {
        Path resolved = target.resolve(entry).normalize();
        if (!resolved.startsWith(target.normalize())) {
            throw new IOException("the archive contains a path that escapes the target: " + entry);
        }
        return resolved;
    }

    private static boolean readFully(InputStream in, byte[] buffer) throws IOException {
        int read = 0;
        while (read < buffer.length) {
            int count = in.read(buffer, read, buffer.length - read);
            if (count < 0) {
                return false;
            }
            read += count;
        }
        return true;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte value : block) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static String readString(byte[] block, int offset, int length) {
        int end = offset;
        while (end < offset + length && block[end] != 0) {
            end++;
        }
        return new String(block, offset, end - offset, java.nio.charset.StandardCharsets.UTF_8).trim();
    }

    private static long readOctal(byte[] block, int offset, int length) {
        String text = new String(block, offset, length, java.nio.charset.StandardCharsets.US_ASCII).trim();
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(text, 8);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static void copyExactly(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buffer = new byte[8192];
        long remaining = size;
        while (remaining > 0) {
            int count = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) {
                throw new IOException("the archive ended in the middle of a file");
            }
            out.write(buffer, 0, count);
            remaining -= count;
        }
        // Tar pads every entry to a whole block.
        skipExactly(in, (BLOCK - (size % BLOCK)) % BLOCK);
    }

    private static void skipExactly(InputStream in, long size) throws IOException {
        long remaining = size;
        byte[] buffer = new byte[8192];
        while (remaining > 0) {
            int count = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) {
                return;
            }
            remaining -= count;
        }
    }
}