package net.hydra.testing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A mail relay that speaks just enough SMTP to be believed, and remembers what it was told.
 *
 * <p>Test-only: it lets a test prove that a message was addressed, authenticated and delivered, and read
 * the body back, without a mail server and without the internet.
 */
public final class FakeSmtpRelay implements AutoCloseable {

        private final ServerSocket server;
        private final Thread worker;
        private final CopyOnWriteArrayList<String> conversation = new CopyOnWriteArrayList<>();
        private volatile String username;
        private volatile String data = "";
        private volatile String recipient = "";

    public FakeSmtpRelay() throws IOException {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            worker = new Thread(this::serve, "fake-smtp");
            worker.setDaemon(true);
            worker.start();
        }

    public int port() {
            return server.getLocalPort();
        }

        private void serve() {
            try (Socket socket = server.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                        StandardCharsets.UTF_8));
                OutputStream out = socket.getOutputStream();
                say(out, "220 fake ESMTP ready");
                String line;
                StringBuilder payload = new StringBuilder();
                while ((line = in.readLine()) != null) {
                    conversation.add(line);
                    String upper = line.toUpperCase(java.util.Locale.ROOT);
                    if (upper.startsWith("EHLO") || upper.startsWith("HELO")) {
                        say(out, "250-fake greets you");
                        say(out, "250-AUTH LOGIN PLAIN");
                        say(out, "250 SIZE 10485760");
                    } else if (upper.startsWith("AUTH LOGIN")) {
                        say(out, "334 " + base64("Username:"));
                        username = decode(in.readLine());
                        conversation.add("*** username");
                        say(out, "334 " + base64("Password:"));
                        decode(in.readLine());
                        conversation.add("*** password");
                        say(out, "235 authenticated");
                    } else if (upper.startsWith("MAIL FROM")) {
                        say(out, "250 sender ok");
                    } else if (upper.startsWith("RCPT TO")) {
                        recipient = line.substring(line.indexOf('<') + 1, line.indexOf('>'));
                        say(out, "250 recipient ok");
                    } else if (upper.startsWith("DATA")) {
                        say(out, "354 go ahead");
                        while ((line = in.readLine()) != null) {
                            if (".".equals(line)) {
                                break;
                            }
                            payload.append(line).append("\r\n");
                        }
                        data = payload.toString();
                        say(out, "250 queued as 1");
                    } else if (upper.startsWith("QUIT")) {
                        say(out, "221 bye");
                        break;
                    } else {
                        say(out, "250 ok");
                    }
                }
            } catch (IOException e) {
                // The test is over; nothing useful to do with a closed socket.
            }
        }

        private static void say(OutputStream out, String line) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private static String base64(String value) {
            return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        private static String decode(String value) {
            return value == null ? "" : new String(Base64.getDecoder().decode(value.trim()), StandardCharsets.UTF_8);
        }

    public String data() {
            return data;
        }

    public String recipient() {
            return recipient;
        }

    public String offeredUsername() {
            return username;
        }

    @Override
    public void close() throws IOException {
            server.close();
        }
    }

