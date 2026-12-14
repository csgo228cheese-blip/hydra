package net.hydra.core;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Unpacking a zip without trusting it.
 *
 * <p>Archives arrive from the internet - a JRE from a vendor, a world an operator uploaded - so every
 * entry is resolved and checked to stay inside the target directory. The alternative is the oldest bug in
 * the book: an entry named {@code ../../etc/something} that writes wherever it likes.
 */
public final class ZipArchives {

    /** Refuses an archive that claims to unpack to more than this, so a zip bomb cannot fill the disk. */
    private static final long MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024;

    private ZipArchives() {
    }

    /**
     * Extracts {@code archive} into {@code target}.
     *
     * @return the single top-level directory the archive contained, when it had exactly one
     * @throws IOException when an entry would land outside {@code target} or the archive is absurd
     */
    public static Path extract(Path archive, Path target) throws IOException {
        Files.createDirectories(target);
        java.util.Set<String> topLevel = new java.util.LinkedHashSet<>();
        long total = 0L;
        try (InputStream in = Files.newInputStream(archive);
             ZipInputStream zip = new ZipInputStream(new BufferedInputStream(in))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.isBlank()) {
                    continue;
                }
                int slash = name.indexOf('/');
                topLevel.add(slash > 0 ? name.substring(0, slash) : name);
                Path destination = target.resolve(name).normalize();
                if (!destination.startsWith(target.normalize())) {
                    throw new IOException("the archive contains an entry that escapes the target: " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }
                Files.createDirectories(destination.getParent());
                long written = 0L;
                try (OutputStream out = Files.newOutputStream(destination)) {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = zip.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                        written += read;
                        total += read;
                        if (total > MAX_TOTAL_BYTES) {
                            throw new IOException("the archive claims to unpack to more than "
                                    + (MAX_TOTAL_BYTES / (1024 * 1024 * 1024)) + " GB");
                        }
                    }
                }
                if (written == 0 && entry.getSize() > 0) {
                    throw new IOException("the archive ended in the middle of " + name);
                }
                copyTime(entry, destination);
            }
        }
        return topLevel.size() == 1 ? target.resolve(topLevel.iterator().next()) : null;
    }

    /** Keeps the archive's timestamp, which matters for an executable that tools may check. */
    private static void copyTime(ZipEntry entry, Path destination) {
        try {
            if (entry.getLastModifiedTime() != null) {
                Files.setLastModifiedTime(destination, entry.getLastModifiedTime());
            }
        } catch (IOException ignored) {
            // Not worth failing an extraction over.
        }
    }
}