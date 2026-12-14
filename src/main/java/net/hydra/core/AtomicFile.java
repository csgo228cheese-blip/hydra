package net.hydra.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Writing a file that must never be observed half-finished.
 *
 * <p>The payload goes to a temporary sibling, is flushed to the storage, and only then
 * replaces the target by rename. A reader - including the operator after a power cut - sees
 * either the old file or the new one. The temporary file is removed on every path out,
 * including failure, so a crash cannot leave debris that a later write would trip over.
 *
 * <p>The temporary name is unique per call, so two writers racing on the same target each
 * have their own file and the rename decides the winner; a shared temporary name would let
 * them interleave into a mixed, unparseable result.
 *
 * <p>The replacement is retried a bounded number of times. On Windows a virus scanner can hold
 * a freshly written file open for a few milliseconds, and the rename then fails with a sharing
 * violation; letting that escape would turn an external scan into a lost state update.
 */
public final class AtomicFile {

    private static final int WRITE_ATTEMPTS = 20;
    private static final long RETRY_DELAY_MILLIS = 10;

    private AtomicFile() {
    }

    public static void write(Path target, String content) throws IOException {
        write(target, content.getBytes(StandardCharsets.UTF_8));
    }

    public static void write(Path target, byte[] payload) throws IOException {
        Path absolute = target.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            try {
                replaceAtomically(absolute, parent, payload);
                return;
            } catch (IOException e) {
                lastFailure = e;
                sleepBeforeRetry();
            }
        }
        throw new IOException("could not replace " + absolute + " after " + WRITE_ATTEMPTS + " attempts",
                lastFailure);
    }

    private static void replaceAtomically(Path target, Path parent, byte[] payload) throws IOException {
        Path tmp = Files.createTempFile(parent, target.getFileName() + ".", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            moveInto(target, tmp);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // A leaked temporary file is better than one that masks the real failure.
            }
        }
    }

    /**
     * Replaces {@code target} with a sibling that is already fully written, retrying the rename. For
     * callers that stream into the temporary file themselves rather than handing over bytes - a download
     * of a few hundred megabytes has no business being held in memory - and still need the same guarantee
     * that a reader sees one whole file or the other.
     */
    public static void replaceWith(Path target, Path prepared) throws IOException {
        Path absolute = target.toAbsolutePath().normalize();
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            try {
                moveInto(absolute, prepared);
                return;
            } catch (IOException e) {
                lastFailure = e;
                sleepBeforeRetry();
            }
        }
        throw new IOException("could not replace " + absolute + " after " + WRITE_ATTEMPTS + " attempts",
                lastFailure);
    }

    /** One attempt at the rename: atomic where the filesystem can, plain replacement where it cannot. */
    private static void moveInto(Path target, Path prepared) throws IOException {
        try {
            Files.move(prepared, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(prepared, target, StandardCopyOption.REPLACE_EXISTING);
        }
        syncDirectoryBestEffort(target.getParent());
    }

    private static void sleepBeforeRetry() throws IOException {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while replacing a file", e);
        }
    }

    /**
     * Flushes the directory entry so the rename itself survives a power cut. POSIX allows
     * this and it is the difference between "durable" and "durable on a good day"; on
     * Windows a directory cannot be opened as a channel, which is why this is best-effort.
     */
    public static void syncDirectoryBestEffort(Path directory) {
        if (directory == null) {
            return;
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException expectedOnWindows) {
            // Documented platform limitation, not an error: the rename is still atomic.
        }
    }
}