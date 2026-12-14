package net.hydra.core;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Directory operations that a server's own files are safe to go through.
 *
 * <p>A server directory is not a trusted tree: it contains whatever a mod or an uploaded world
 * put there, and that can include a symbolic link pointing anywhere on the host. Every walk
 * here therefore refuses to follow links, so "delete this server" can never become "delete
 * whatever that link pointed at".
 */
public final class FileTree {

    private FileTree() {
    }

    /**
     * Deletes a directory and everything under it. A path that does not exist is a no-op.
     *
     * @throws IllegalArgumentException when {@code root} is a filesystem root, which is only
     *                                  ever a bug in the caller
     */
    public static void deleteRecursively(Path root) throws IOException {
        if (root == null) {
            throw new IllegalArgumentException("root must not be null");
        }
        Path target = root.toAbsolutePath().normalize();
        if (target.getParent() == null) {
            throw new IllegalArgumentException("refusing to delete the filesystem root: " + target);
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(target);
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(target)) {
            for (Path entry : entries) {
                deleteRecursively(entry);
            }
        }
        Files.deleteIfExists(target);
    }

    /** Total size of the regular files under {@code root}, in bytes. Links are not followed. */
    public static long size(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return 0L;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return Files.isRegularFile(root, LinkOption.NOFOLLOW_LINKS) ? Files.size(root) : 0L;
        }
        long total = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                total += size(entry);
            }
        }
        return total;
    }
}
