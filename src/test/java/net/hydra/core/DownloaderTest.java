package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The download path: what arrives must be what was promised, and what does not match must not
 * survive.
 */
class DownloaderTest {

    private static final byte[] JAR = "this stands in for a server jar".getBytes(StandardCharsets.UTF_8);

    private static Software software(String url, String checksum, Software.Checksum algorithm) {
        return new Software("paper", "Paper", "1.21.4", "232", "paper.jar", url, checksum, algorithm,
                JAR.length, 21, List.of(), false);
    }

    /**
     * No half-written file survives, whatever the downloader chose to call it. The temporary name is unique
     * per call, so naming it exactly would be a test of the naming scheme rather than of the promise.
     */
    private static void assertNoPartialFilesIn(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            List<String> leftovers = files.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".part") || name.endsWith(".tmp"))
                    .toList();
            assertTrue(leftovers.isEmpty(), "a partial file was left behind: " + leftovers);
        }
    }

    private static HttpServer serve(byte[] body, int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jar", exchange -> {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    /**
     * What makes two simultaneous downloads of the same file safe is the name of the file they write
     * through: it cannot be derived from the target alone, or the second one truncates the first one's
     * transfer and neither ends up with bytes that pass its checksum. The temporary file already exists by
     * the time the request reaches the server, so this is checked from inside the handler - deterministic,
     * where timing two transfers against each other only catches the bug on a slow day.
     */
    @Test
    void aDownloadNeverSharesItsTemporaryFileWithAnotherOne(@TempDir Path dir) throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> seenDuringTransfer = new java.util.concurrent.atomic.AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jar", exchange -> {
            try (var files = Files.list(dir)) {
                seenDuringTransfer.set(files.map(path -> path.getFileName().toString())
                        .filter(name -> !"paper.jar".equals(name))
                        .findFirst()
                        .orElse("(nothing)"));
            }
            exchange.sendResponseHeaders(200, JAR.length);
            exchange.getResponseBody().write(JAR);
            exchange.close();
        });
        server.start();
        try {
            new Downloader().download(software("http://127.0.0.1:" + server.getAddress().getPort() + "/jar",
                    sha256Of(JAR), Software.Checksum.SHA256), dir);

            assertNotEquals("paper.jar.part", seenDuringTransfer.get(),
                    "a second download of the same file would otherwise truncate the first one's bytes");
            assertTrue(seenDuringTransfer.get().endsWith(".part"), seenDuringTransfer.get());
            assertNoPartialFilesIn(dir);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aVerifiedDownloadLandsInPlaceAndLeavesNoPartialFile(@TempDir Path dir) throws Exception {
        String sha256 = sha256Of(JAR);
        HttpServer server = serve(JAR, 200);
        try {
            Path installed = new Downloader().download(
                    software("http://127.0.0.1:" + server.getAddress().getPort() + "/jar", sha256,
                            Software.Checksum.SHA256), dir);

            assertEquals("paper.jar", installed.getFileName().toString());
            assertEquals("this stands in for a server jar", Files.readString(installed));
            assertNoPartialFilesIn(dir);
        } finally {
            server.stop(0);
        }
    }

    /**
     * A transfer the link broke off is picked up where it stopped instead of starting over.
     *
     * <p>A release is ten megabytes, and a container's link can be slow enough for that to take an hour: losing
     * every byte of it because the connection dropped is what a live deployment hit, where the same command
     * failed and then succeeded, with the whole file downloaded twice.
     */
    @Test
    void aTransferThatBreaksOffIsPickedUpWhereItStopped(@TempDir Path dir) throws Exception {
        byte[] body = new byte[128 * 1024];
        new java.util.Random(7L).nextBytes(body);
        java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jar", exchange -> {
            int attempt = requests.incrementAndGet();
            String range = exchange.getRequestHeaders().getFirst("Range");
            long from = 0L;
            if (range != null && range.startsWith("bytes=")) {
                from = Long.parseLong(range.substring("bytes=".length()).split("-")[0]);
            }
            try {
                if (attempt == 1) {
                    // Half the length promised, half of it sent, and the connection closed: a broken transfer.
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body, 0, body.length / 2);
                    exchange.close();
                    return;
                }
                exchange.getResponseHeaders().add("Content-Range",
                        "bytes " + from + "-" + (body.length - 1) + "/" + body.length);
                exchange.sendResponseHeaders(206, body.length - from);
                exchange.getResponseBody().write(body, (int) from, (int) (body.length - from));
                exchange.close();
            } catch (IOException ignored) {
                // The client can hang up first; what it kept is what this test is about.
            }
        });
        server.start();
        try {
            Path installed = new Downloader().download(
                    software("http://127.0.0.1:" + server.getAddress().getPort() + "/jar", sha256Of(body),
                            Software.Checksum.SHA256), dir);

            assertEquals(2, requests.get(), "the second attempt asks for the rest, not for all of it");
            assertArrayEquals(body, Files.readAllBytes(installed));
        } finally {
            server.stop(0);
        }
    }

    /**
     * A server that ignores a range request is answered honestly: the file starts again from its beginning.
     *
     * <p>Joining a full answer onto the bytes of a broken one would produce a file that is longer than the release
     * and fails its checksum - so the resume has to notice that the answer is not a piece.
     */
    @Test
    void aServerThatIgnoresTheRangeStartsTheFileAgain(@TempDir Path dir) throws Exception {
        byte[] body = new byte[128 * 1024];
        new java.util.Random(11L).nextBytes(body);
        java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> secondRequest = new java.util.concurrent.atomic.AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jar", exchange -> {
            int attempt = requests.incrementAndGet();
            try {
                if (attempt == 1) {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body, 0, body.length / 2);
                    exchange.close();
                    return;
                }
                secondRequest.set(String.valueOf(exchange.getRequestHeaders().getFirst("Range")));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            } catch (IOException ignored) {
                // The client can hang up first; what it kept is what this test is about.
            }
        });
        server.start();
        try {
            Path installed = new Downloader().download(
                    software("http://127.0.0.1:" + server.getAddress().getPort() + "/jar", sha256Of(body),
                            Software.Checksum.SHA256), dir);

            assertEquals(2, requests.get());
            assertTrue(secondRequest.get().startsWith("bytes="),
                    "the second attempt asks for a resume: " + secondRequest.get());
            assertArrayEquals(body, Files.readAllBytes(installed),
                    "a full answer after a resume must replace the bytes, not be appended to them");
        } finally {
            server.stop(0);
        }
    }

    /**
     * A transfer that goes quiet is treated as broken instead of being read for ever.
     *
     * <p>The request timeout bounds a connection and the answer's headers; nothing bounds a body, so a link that
     * goes silent half way used to leave the read blocked and an update that had already failed look like one that
     * never finishes. The server here promises 64 KB, sends one of them and then says nothing more: the download
     * has to end, on its own, and leave nothing behind.
     */
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void aTransferThatGoesQuietIsGivenUpOnRatherThanReadForEver(@TempDir Path dir) throws Exception {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread server = new Thread(() -> {
                try (java.net.Socket client = socket.accept()) {
                    java.io.InputStream request = client.getInputStream();
                    int seen;
                    StringBuilder head = new StringBuilder();
                    while ((seen = request.read()) >= 0) {
                        head.append((char) seen);
                        if (head.toString().endsWith("\r\n\r\n")) {
                            break;
                        }
                    }
                    client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 65536\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    client.getOutputStream().write(new byte[1024]);
                    client.getOutputStream().flush();
                    // And then nothing at all: not a closed connection, a silent one.
                    Thread.sleep(60_000L);
                } catch (IOException | InterruptedException ignored) {
                    // The client hung up, which is what the downloader is expected to do.
                }
            }, "quiet-server");
            server.setDaemon(true);
            server.start();

            Downloader impatient = new Downloader("test", java.time.Duration.ofSeconds(5),
                    java.time.Duration.ofMillis(300), 1);
            IOException error = assertThrows(IOException.class, () -> impatient.download(
                    software("http://127.0.0.1:" + socket.getLocalPort() + "/jar", sha256Of(JAR),
                            Software.Checksum.SHA256), dir));

            assertFalse(error instanceof java.net.SocketTimeoutException, "the read was unblocked: " + error);
            assertFalse(Files.exists(dir.resolve("paper.jar")), "a half transfer must not be installed");
            assertNoPartialFilesIn(dir);
        }
    }

    /**
     * A name that does not resolve is answered at once, not six times over.
     *
     * <p>It is the same answer every time, and a container whose resolver is broken needs to hear about it now
     * rather than after forty-five seconds of pauses. The name here cannot resolve anywhere: {@code .invalid} is
     * reserved for exactly this.
     */
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void aNameThatDoesNotResolveIsNotAskedAgain(@TempDir Path dir) {
        long began = System.currentTimeMillis();
        IOException error = assertThrows(IOException.class, () -> new Downloader().download(
                software("https://hydra-does-not-resolve.invalid/hydra.jar", "", Software.Checksum.NONE), dir));
        long took = System.currentTimeMillis() - began;

        assertTrue(took < 5_000L, "an unresolvable name is not worth another attempt: took " + took + " ms");
        assertTrue(error.getMessage().contains("hydra-does-not-resolve.invalid"), error.getMessage());
    }

    @Test
    void aDownloadThatDoesNotMatchIsDeletedAndRefused(@TempDir Path dir) {
        HttpServer server = null;
        try {
            server = serve(JAR, 200);
            String wrong = "0".repeat(64);
            Software software = software("http://127.0.0.1:" + server.getAddress().getPort() + "/jar", wrong,
                    Software.Checksum.SHA256);

            Downloader.ChecksumMismatchException error = assertThrows(Downloader.ChecksumMismatchException.class,
                    () -> new Downloader().download(software, dir));

            assertTrue(error.getMessage().contains("does not match"), error.getMessage());
            assertFalse(Files.exists(dir.resolve("paper.jar")), "a mismatched file must not be installed");
            assertNoPartialFilesIn(dir);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            if (server != null) {
                server.stop(0);
            }
        }
    }

    @Test
    void anHttpErrorIsReportedWithItsStatus(@TempDir Path dir) throws Exception {
        HttpServer server = serve("not found".getBytes(StandardCharsets.UTF_8), 404);
        try {
            Software software = software("http://127.0.0.1:" + server.getAddress().getPort() + "/jar", "",
                    Software.Checksum.NONE);

            IOException error = assertThrows(IOException.class, () -> new Downloader().download(software, dir));
            assertTrue(error.getMessage().contains("404"), error.getMessage());
            assertFalse(Files.exists(dir.resolve("paper.jar")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aLocalFileIsAcceptedForACacheSeededByHand(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("cached.jar");
        Files.write(source, JAR);

        Path installed = new Downloader().download(
                software(source.toUri().toString(), sha256Of(JAR), Software.Checksum.SHA256),
                dir.resolve("instances").resolve("survival"));

        assertEquals("this stands in for a server jar", Files.readString(installed));
    }

    @Test
    void aProviderWithoutAChecksumIsDownloadedAndSaidToBeUnverifiable(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("fabric.jar");
        Files.write(source, JAR);

        Software software = software(source.toUri().toString(), "", Software.Checksum.NONE);
        Path installed = new Downloader().download(software, dir);

        assertTrue(Files.exists(installed));
        assertFalse(software.isVerifiable(), "the catalogue must not pretend this one was checked");
    }

    @Test
    void theDigestMatchesTheKnownValueForAFile() throws Exception {
        Path file = Files.writeString(Path.of(System.getProperty("java.io.tmpdir"), "hydra-digest.txt"), "abc");
        try {
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    Downloader.digest(file, "SHA-256"));
            assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Downloader.digest(file, "SHA-1"));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static String sha256Of(byte[] bytes) throws IOException {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }
}