package net.hydra.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The Source RCON protocol, which is how a running Minecraft server can be asked questions.
 *
 * <p>Commands normally go in on standard input, and that is what the console uses. RCON answers the one
 * question a pipe cannot: who is playing right now. It is genuinely optional here - a server with RCON
 * switched off simply cannot be asked - so every failure is a plain {@link IOException} a caller can
 * report, never a silent empty answer.
 *
 * <p>The framing is: a little-endian length, a request id, a type, the payload, and two trailing null
 * bytes. A reply that does not fit in one packet arrives as several, terminated by an empty one.
 */
public final class Rcon implements AutoCloseable {

    /** Types, as the protocol numbers them. */
    static final int TYPE_RESPONSE = 0;
    static final int TYPE_COMMAND = 2;
    static final int TYPE_AUTH = 3;

    /** Nothing is answered forever: a server mid-restart holds a socket open without replying. */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long a second packet is waited for after the first one arrived.
     *
     * <p>The protocol describes a fragmented answer as several packets ending with an empty one, but a
     * server that answers in one packet (Paper does) keeps the connection open and sends nothing else.
     * Waiting for a terminator that is not coming cost every player-list question the full timeout, so a
     * completed answer is recognised by a short silence instead.
     */
    private static final int FRAGMENT_WAIT_MILLIS = 300;

    /** The id of the "there is nothing more" packet a fragmented answer ends with. */
    private static final int FRAGMENT_ID = 0;

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private int nextId = 1;

    public Rcon(String host, int port, String password) throws IOException {
        this(host, port, password, DEFAULT_TIMEOUT);
    }

    /**
     * Connects and authenticates.
     *
     * @throws IOException when the connection fails, the server rejects the password, or it does not answer
     */
    public Rcon(String host, int port, String password, Duration timeout) throws IOException {
        socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), (int) timeout.toMillis());
            socket.setSoTimeout((int) timeout.toMillis());
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
        } catch (IOException e) {
            closeQuietly();
            throw new IOException("could not reach the server's RCON on " + host + ":" + port + ": "
                    + e.getMessage(), e);
        }
        int id = nextId++;
        try {
            send(id, TYPE_AUTH, password == null ? "" : password);
            Frame response;
            try {
                response = read();
            } catch (java.net.SocketTimeoutException e) {
                throw new IOException("the server did not answer its RCON within " + timeout.toSeconds() + "s", e);
            }
            if (response == null) {
                throw new IOException("the server closed the RCON connection instead of answering");
            }
            if (response.id() == -1) {
                throw new IOException("the server rejected the RCON password");
            }
        } catch (IOException e) {
            closeQuietly();
            throw e;
        }
    }

    /**
     * Runs one command and returns everything the server said.
     *
     * @throws IOException when the command could not be delivered or nothing came back
     */
    public String command(String command) throws IOException {
        int id = nextId++;
        send(id, TYPE_COMMAND, command);
        Frame first = read();
        if (first == null || first.type() != TYPE_RESPONSE || first.id() == FRAGMENT_ID) {
            return "";
        }
        StringBuilder answer = new StringBuilder(first.body());
        if (first.body().isEmpty()) {
            return "";
        }
        // A complete answer is usually one packet. More are read only if they arrive while the answer is
        // still being collected, which is what a fragmented reply looks like on the wire.
        int previousTimeout = socket.getSoTimeout();
        try {
            socket.setSoTimeout(FRAGMENT_WAIT_MILLIS);
            while (true) {
                Frame next = read();
                if (next == null || next.type() != TYPE_RESPONSE || next.id() == FRAGMENT_ID) {
                    break;
                }
                answer.append(next.body());
                if (next.body().isEmpty()) {
                    break;
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            // Nothing more was coming: the answer is complete.
        } finally {
            socket.setSoTimeout(previousTimeout);
        }
        return answer.toString();
    }

    /** The players online, from the server's own {@code list} command, or empty when it has none. */
    public List<String> players() throws IOException {
        return parseList(command("list"));
    }

    /**
     * Reads a {@code list} answer: "There are 2 of a max of 20 players online: alice, bob". Servers in other
     * languages, and modded servers with their own phrasing, still end with a colon and a list - and a
     * server with nobody on says "There are 0 of a max of 20 players online:" with nothing after it.
     */
    public static List<String> parseList(String answer) {
        if (answer == null || answer.isBlank()) {
            return List.of();
        }
        int colon = answer.lastIndexOf(':');
        String names = colon >= 0 ? answer.substring(colon + 1) : answer;
        List<String> players = new ArrayList<>();
        for (String piece : names.split(",")) {
            String name = piece.trim();
            if (!name.isEmpty()) {
                players.add(name);
            }
        }
        return players;
    }

    /** The reply the server actually sent, for a test that wants to see the frames. */
    public static Frame decode(byte[] response) throws IOException {
        if (response.length < 10) {
            throw new IOException("an RCON packet is at least 10 bytes, this one is " + response.length);
        }
        ByteBuffer buffer = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN);
        int length = buffer.getInt();
        if (length < 8 || length > response.length - 4) {
            throw new IOException("an RCON packet claims " + length + " bytes, which does not fit");
        }
        int id = buffer.getInt();
        int type = buffer.getInt();
        byte[] payload = new byte[length - 8];
        buffer.get(payload);
        int end = payload.length;
        while (end > 0 && payload[end - 1] == 0) {
            end--;
        }
        return new Frame(id, type, new String(payload, 0, end, StandardCharsets.UTF_8));
    }

    /** The bytes of one packet, which is what the tests check against the protocol. */
    public static byte[] encode(int id, int type, String body) {
        byte[] text = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
        int length = 4 + 4 + text.length + 2;
        ByteBuffer buffer = ByteBuffer.allocate(4 + length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(length);
        buffer.putInt(id);
        buffer.putInt(type);
        buffer.put(text);
        buffer.put((byte) 0);
        buffer.put((byte) 0);
        return buffer.array();
    }

    /** One decoded packet. Public so a test can check the framing without a socket. */
    public record Frame(int id, int type, String body) {
    }

    private void send(int id, int type, String body) throws IOException {
        out.write(encode(id, type, body));
        out.flush();
    }

    private Frame read() throws IOException {
        int length;
        try {
            // The protocol is little-endian, and DataInputStream reads big-endian: without this the length
            // comes back as two hundred million bytes and the read never completes.
            length = Integer.reverseBytes(in.readInt());
        } catch (java.io.EOFException e) {
            return null;
        }
        if (length < 10 || length > 4 * 1024 * 1024) {
            throw new IOException("the server sent a packet of " + length + " bytes, which is not RCON");
        }
        byte[] rest = new byte[length];
        in.readFully(rest);
        ByteBuffer buffer = ByteBuffer.allocate(4 + length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(length);
        buffer.put(rest);
        return decode(buffer.array());
    }

    private void closeQuietly() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing a socket that already failed is not worth reporting.
        }
    }

    @Override
    public void close() {
        closeQuietly();
    }
}