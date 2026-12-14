package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * RCON, checked against a server that speaks the protocol.
 *
 * <p>What it is for here is one question a pipe cannot answer - who is playing - so the tests are about
 * getting that answer truthfully: the password is really sent, a refusal is an error rather than an empty
 * list, and a long reply that arrives in pieces is put back together.
 *
 * <p>The server below is deliberately written with the same {@link Rcon#encode} the client uses for its
 * frames in the assertions, but it parses what arrives by hand, so the two are not the same code checking
 * itself.
 */
class RconTest {

    /** A server that authenticates one password and answers one command, optionally in two pieces. */
    private static final class Stub implements AutoCloseable {
        private final ServerSocket socket;
        private final Thread worker;
        private final List<String> commands = new CopyOnWriteArrayList<>();
        private final int lingerMillis;

        Stub(String password, String command, String answer, boolean fragmented) throws IOException {
            this(password, command, answer, fragmented, 0);
        }

        Stub(String password, String command, String answer, boolean fragmented, int lingerMillis)
                throws IOException {
            this.lingerMillis = lingerMillis;
            socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            worker = new Thread(() -> serve(password, command, answer, fragmented), "rcon-stub");
            worker.setDaemon(true);
            worker.start();
        }

        private void serve(String password, String command, String answer, boolean fragmented) {
            while (!socket.isClosed()) {
                Socket client;
                try {
                    client = socket.accept();
                } catch (IOException e) {
                    return;
                }
                try (Socket accepted = client) {
                    DataInputStream in = new DataInputStream(accepted.getInputStream());
                    DataOutputStream out = new DataOutputStream(accepted.getOutputStream());
                    Frame auth = read(in);
                    boolean ok = password.equals(auth.body());
                    // The protocol says a rejected password is answered with id -1, not with an error type.
                    write(out, ok ? auth.id() : -1, 2, "");
                    if (!ok) {
                        continue;
                    }
                    Frame request = read(in);
                    commands.add(request.body());
                    String reply = request.body().equals(command) ? answer : "unknown command";
                    if (fragmented && reply.length() > 8) {
                        write(out, request.id(), 0, reply.substring(0, 8));
                        write(out, request.id(), 0, reply.substring(8));
                        write(out, 0, 0, "");
                    } else {
                        write(out, request.id(), 0, reply);
                    }
                    if (lingerMillis > 0) {
                        try {
                            Thread.sleep(lingerMillis);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                } catch (IOException e) {
                    return;
                }
            }
        }

        int port() {
            return socket.getLocalPort();
        }

        List<String> commands() {
            return List.copyOf(commands);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private record Frame(int id, int type, String body) {
    }

    private static Frame read(DataInputStream in) throws IOException {
        int length = Integer.reverseBytes(in.readInt());
        byte[] rest = new byte[length];
        in.readFully(rest);
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(4 + length)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(length);
        buffer.put(rest);
        return decode(buffer.array());
    }

    private static void write(DataOutputStream out, int id, int type, String body) throws IOException {
        out.write(Rcon.encode(id, type, body));
        out.flush();
    }

    /** Parses a packet without using {@link Rcon#decode}, so the framing is checked independently. */
    private static Frame decode(byte[] frame) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.getInt();
        int id = buffer.getInt();
        int type = buffer.getInt();
        byte[] payload = new byte[buffer.remaining()];
        buffer.get(payload);
        int end = payload.length;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        return new Frame(id, type, new String(payload, 0, end, java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void aCommandIsAnsweredAndThePlayerListIsReadFromIt() throws Exception {
        try (Stub server = new Stub("the-rcon-password", "list",
                "There are 2 of a max of 20 players online: alice, bob", false)) {
            try (Rcon rcon = new Rcon("127.0.0.1", server.port(), "the-rcon-password")) {

                assertEquals(List.of("alice", "bob"), rcon.players());
            }
            assertEquals(List.of("list"), server.commands(), "the command is what was asked");
        }
    }

    @Test
    void aWrongPasswordIsAnErrorAndNotAnEmptyAnswer() throws Exception {
        try (Stub server = new Stub("something-else", "list", "ignored", false)) {
            IOException error = assertThrows(IOException.class,
                    () -> new Rcon("127.0.0.1", server.port(), "the-rcon-password"));

            assertTrue(error.getMessage().contains("rejected"), error.getMessage());
        }
    }

    @Test
    void anAnswerThatArrivesInPiecesIsPutBackTogether() throws Exception {
        try (Stub server = new Stub("pw", "list", "There are 1 of a max of 20 players online: operator", true)) {
            try (Rcon rcon = new Rcon("127.0.0.1", server.port(), "pw")) {

                assertEquals(List.of("operator"), rcon.players());
            }
        }
    }

    @Test
    void aServerThatKeepsTheConnectionOpenAfterOneAnswerIsNotWaitedOn() throws Exception {
        // Paper answers with a single packet and keeps the socket open: the protocol's empty terminator
        // never arrives, and waiting for it made every question cost the whole timeout.
        try (Stub server = new Stub("pw", "list",
                "There are 1 of a max of 20 players online: operator", false, 5_000)) {
            long started = System.nanoTime();
            try (Rcon rcon = new Rcon("127.0.0.1", server.port(), "pw")) {
                assertEquals(List.of("operator"), rcon.players());
            }
            long millis = (System.nanoTime() - started) / 1_000_000L;
            assertTrue(millis < 3_000L, "a complete answer must not wait out the timeout (took " + millis + "ms)");
        }
    }

    @Test
    void aServerThatAcceptsAndNeverAnswersIsReportedRatherThanWaitedOnForever() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread accepter = new Thread(() -> {
                try {
                    silent.accept();
                } catch (IOException ignored) {
                    // The test is over.
                }
            });
            accepter.setDaemon(true);
            accepter.start();

            IOException error = assertThrows(IOException.class,
                    () -> new Rcon("127.0.0.1", silent.getLocalPort(), "whatever", Duration.ofMillis(300)));

            assertTrue(error.getMessage().contains("did not answer") || error.getMessage().contains("closed"),
                    error.getMessage());
        }
    }

    @Test
    void connectingToAPortNobodyListensOnIsReportedWithTheAddress() {
        IOException error = assertThrows(IOException.class,
                () -> new Rcon("127.0.0.1", 1, "whatever", Duration.ofMillis(300)));

        assertTrue(error.getMessage().contains("RCON"), error.getMessage());
        assertTrue(error.getMessage().contains("127.0.0.1:1"), error.getMessage());
    }

    @Test
    void anEmptyServerSaysItHasNobodyAndThatIsNotAPlayerNamedNothing() {
        assertEquals(List.of(), Rcon.parseList("There are 0 of a max of 20 players online:"));
        assertEquals(List.of(), Rcon.parseList(""));
        assertEquals(List.of(), Rcon.parseList(null));
        assertEquals(List.of("alice"), Rcon.parseList("There is 1 of a max of 20 players online: alice"));
    }

    @Test
    void theFramingIsTheOneTheProtocolDescribes() throws IOException {
        byte[] frame = Rcon.encode(7, 2, "list");

        assertEquals(4 + 4 + 4 + 4 + 2, frame.length, "length + id + type + body + two nulls");
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        assertEquals(14, buffer.getInt(0), "the length counts everything after itself");
        assertEquals(7, buffer.getInt(4));
        assertEquals(2, buffer.getInt(8));
        assertEquals("list", Rcon.decode(frame).body());
        assertEquals(7, Rcon.decode(frame).id());
    }

    @Test
    void aPacketThatIsNotRconIsRefused() {
        assertThrows(IOException.class, () -> Rcon.decode(new byte[]{1, 2, 3}));
        assertThrows(IOException.class, () -> Rcon.decode(new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0}));
    }
}