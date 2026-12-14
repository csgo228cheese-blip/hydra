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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Fetches a file and refuses to keep it unless the checksum matches.
 *
 * <p>Two details matter more than they look. The download lands in a temporary file next to its
 * destination and is only moved into place after it verifies, so a truncated or tampered download
 * can never become the jar we run. And the temporary file is always removed, including on failure - 
 * a failed download that leaves 60 MB behind is a failed download that runs the disk out.
 */
public final class Downloader {

    /** A download that has not produced a byte in this long is not going to. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http;
    private final String userAgent;

    public Downloader() {
        this("hydra-core");
    }

    public Downloader(String userAgent) {
        this.userAgent = userAgent;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    /** Raised when what arrived is not what was promised. */
    public static final class ChecksumMismatchException extends IOException {
        public ChecksumMismatchException(String message) {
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
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(READ_TIMEOUT)
                .header("User-Agent", userAgent)
                .GET()
                .build();
        System.out.println("[hydra] downloading " + url);
        try (OutputStream out = Files.newOutputStream(target)) {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            System.out.println("[hydra] download answered " + response.statusCode() + " (" + response.version()
                    + ", " + response.headers().firstValue("content-length").orElse("unknown") + " bytes)");
            if (response.statusCode() / 100 != 2) {
                throw new IOException("the download answered " + response.statusCode() + " for " + url);
            }
            try (InputStream in = response.body()) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0L;
                long reported = 0L;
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
                System.out.println("[hydra]   " + (total / 1024) + " KB received");
                progress.accept(total);
            }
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
