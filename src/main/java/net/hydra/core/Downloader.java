package net.hydra.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Fetches a file and refuses to keep it unless the checksum matches.
 *
 * <p>Three details matter more than they look. The download lands in a temporary file next to its
 * destination and is only moved into place after it verifies, so a truncated or tampered download
 * can never become the jar we run. The temporary file is always removed, including on failure -
 * a failed download that leaves 60 MB behind is a failed download that runs the disk out. And a
 * transfer that breaks off is picked up where it stopped, because a container's link can be slow
 * enough that ten megabytes take an hour, and losing all of it to one dropped connection is a
 * release that cannot be installed at all.
 */
public final class Downloader {

    /** A download that has not produced a byte in this long is not going to. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

    /** How many times a transfer that broke off is picked up again before it is given up on. */
    private static final int MAX_TRANSFER_ATTEMPTS = 4;

    /** How long to let a link settle before asking it for the rest. */
    private static final Duration RETRY_PAUSE = Duration.ofSeconds(3);

    private final HttpClient http;
    private final String userAgent;

    public Downloader() {
        this("hydra-core");
    }

    public Downloader(String userAgent) {
        this.userAgent = userAgent;
        this.http = HttpClients.shared();
    }

    /** Raised when what arrived is not what was promised. */
    public static final class ChecksumMismatchException extends IOException {
        public ChecksumMismatchException(String message) {
            super(message);
        }
    }

    /** An answer the server will keep giving: asking again would only make the operator wait for it. */
    private static final class RefusedException extends IOException {
        RefusedException(String message) {
            super(message);
        }
    }

    /**
     * Downloads straight into {@code directory} under the software's own file name.
     *
     * @return the file that is now in place
     * @throws ChecksumMismatchException when the bytes do not match what the provider published
     */
    public Path download(Software software, Path directory) throws IOException, InterruptedException {
        return download(software, directory, bytes -> { });
    }

    /** The same, reporting how much has arrived so a slow download is visibly progressing. */
    public Path download(Software software, Path directory, java.util.function.LongConsumer progress)
            throws IOException, InterruptedException {
        Files.createDirectories(directory);
        Path destination = directory.resolve(software.fileName());
        // The temporary name is unique per call. Two downloads of the same file into the same directory - 
        // the same JRE asked for by two requests at once, say - would otherwise stream into one archive
        // file, overwrite each other's bytes and leave neither of them a file that passes its checksum.
        Path temporary = Files.createTempFile(directory, software.fileName() + ".", ".part");
        try {
            fetch(software.url(), temporary, progress);
            verify(software, temporary);
            AtomicFile.replaceWith(destination, temporary);
            return destination;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void fetch(String url, Path target, java.util.function.LongConsumer progress)
            throws IOException, InterruptedException {
        URI uri = URI.create(url);
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            // A local source, used by tests and by an operator seeding a cache by hand.
            try (InputStream in = Files.newInputStream(Path.of(uri))) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return;
        }
        IOException broken = null;
        for (int attempt = 1; attempt <= MAX_TRANSFER_ATTEMPTS; attempt++) {
            // What is already on disk is what this attempt does not ask for again. Read from the file rather than
            // remembered, so a partial write that was not flushed is not mistaken for bytes the server has.
            long already = Files.exists(target) ? Files.size(target) : 0L;
            try {
                transfer(uri, target, already, progress, attempt);
                return;
            } catch (RefusedException e) {
                throw e;
            } catch (IOException e) {
                if (Thread.currentThread().isInterrupted()) {
                    // A shutdown, or an operator who removed the server, is not a broken link.
                    throw e;
                }
                broken = e;
            }
            if (attempt < MAX_TRANSFER_ATTEMPTS) {
                System.out.println("[hydra] the transfer broke off after " + Files.size(target) + " bytes ("
                        + broken.getMessage() + "); asking for the rest");
                Thread.sleep(RETRY_PAUSE.toMillis());
            }
        }
        throw broken;
    }

    /**
     * One attempt, appended to whatever is already in the file, which is what makes a retry a resume.
     *
     * @param already the bytes on disk, sent as a range so the server starts where the last attempt stopped
     * @param attempt which attempt this is, for the line an operator reads
     */
    private void transfer(URI uri, Path target, long already, java.util.function.LongConsumer progress, int attempt)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(READ_TIMEOUT)
                .header("User-Agent", userAgent)
                .GET();
        if (already > 0) {
            builder.header("Range", "bytes=" + already + "-");
        }
        System.out.println(attempt == 1
                ? "[hydra] downloading " + uri
                : "[hydra] downloading " + uri + " again, from byte " + already);
        HttpResponse<InputStream> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        System.out.println("[hydra] download answered " + status + " (" + response.version() + ", "
                + response.headers().firstValue("content-length").orElse("unknown") + " bytes)");
        if (status == 206) {
            // The piece we asked for, and the answer has to say it starts where the last attempt stopped. A 206
            // without a Content-Range is not something to guess at: the bytes would be joined to a file they do
            // not continue.
            long from = startOf(response.headers().firstValue("content-range").orElse(""));
            if (from < 0) {
                throw new IOException("the server answered a partial download (" + status
                        + ") without saying where it starts");
            }
            if (from != already) {
                throw new IOException("the server answered a range starting at " + from + " instead of " + already);
            }
        } else if (status / 100 == 2) {
            // A full answer, either because nothing was asked for or because the range was ignored: the bytes on
            // disk are not part of this answer, so this file starts again from its beginning.
            already = 0L;
        } else if (status >= 500 || status == 429) {
            throw new IOException("the download answered " + status + " for " + uri);
        } else {
            throw new RefusedException("the download answered " + status + " for " + uri);
        }
        long declared = response.headers().firstValueAsLong("content-length").orElse(-1L);
        java.nio.file.OpenOption[] how = already > 0
                ? new java.nio.file.OpenOption[] {StandardOpenOption.WRITE, StandardOpenOption.APPEND}
                : new java.nio.file.OpenOption[] {StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.CREATE};
        long total = already;
        try (OutputStream out = Files.newOutputStream(target, how)) {
            try (InputStream in = response.body()) {
                byte[] buffer = new byte[64 * 1024];
                long reported = total;
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (Thread.currentThread().isInterrupted()) {
                        // A shutdown, or an operator who removed the server, must stop the transfer
                        // rather than finish writing a jar into a directory that is going away.
                        throw new IOException("the download was interrupted");
                    }
                    out.write(buffer, 0, read);
                    total += read;
                    if (total - reported >= 5L * 1024 * 1024) {
                        reported = total;
                        progress.accept(total);
                    }
                }
            }
        }
        System.out.println("[hydra]   " + (total / 1024) + " KB received");
        progress.accept(total);
        if (declared >= 0 && total - already != declared) {
            // The body ended before the length it announced. What arrived stays on disk: the next attempt asks
            // for the rest of it, and the checksum is still what decides whether any of it is kept.
            throw new IOException("the transfer ended after " + (total - already) + " of " + declared + " bytes");
        }
    }

    /** Where a {@code bytes 0-99/100} answer says the piece starts, or -1 when it does not say. */
    private static long startOf(String contentRange) {
        String value = contentRange.trim();
        if (!value.startsWith("bytes ")) {
            return -1L;
        }
        int dash = value.indexOf('-', "bytes ".length());
        if (dash < 0) {
            return -1L;
        }
        try {
            return Long.parseLong(value.substring("bytes ".length(), dash).trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private void verify(Software software, Path file) throws IOException {
        if (!software.isVerifiable()) {
            return;
        }
        String algorithm = switch (software.checksumAlgorithm()) {
            case SHA256 -> "SHA-256";
            case SHA1 -> "SHA-1";
            case MD5 -> "MD5";
            case NONE -> "";
        };
        String actual = digest(file, algorithm);
        if (!actual.equalsIgnoreCase(software.checksum())) {
            throw new ChecksumMismatchException("the download does not match the published "
                    + software.checksumAlgorithm().label() + ": expected " + software.checksum()
                    + ", got " + actual + " - the file was removed");
        }
    }

    /** The digest of a file, for callers that want to record what they received. */
    public static String digest(Path file, String algorithm) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("this JVM cannot compute " + algorithm, e);
        }
    }
}
