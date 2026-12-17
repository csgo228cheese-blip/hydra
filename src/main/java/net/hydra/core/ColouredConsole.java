package net.hydra.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * This core's console, coloured on its way out: a warning yellow, an error red, and everything else exactly as it
 * was written.
 *
 * <p>Only whole lines are coloured, and only on their way to the console the host shows. A line a server wrote for
 * itself already carries its own colour and is left exactly as it arrived; a line that arrived plain is coloured
 * when it names a warning or an error level (see {@link Ansi#coloured}) and is otherwise left alone, so a colour
 * in the console always means the same thing.
 *
 * <p>Lines are collected as bytes rather than as characters, because a player's name or a chat message can be any
 * unicode and a write boundary can fall in the middle of one: decoding only complete lines is what keeps a name
 * spelled the way its owner spelled it.
 */
public final class ColouredConsole extends OutputStream {

    private final OutputStream out;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    public ColouredConsole(OutputStream out) {
        this.out = out;
    }

    @Override
    public synchronized void write(int oneByte) throws IOException {
        write(new byte[] {(byte) oneByte}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        for (int i = 0; i < length; i++) {
            byte value = bytes[offset + i];
            if (value == '\n') {
                String line = pending.toString(StandardCharsets.UTF_8);
                pending.reset();
                // The '\r' of a Windows line ending belongs to the ending, not to the text: left in, the colour
                // reset would be written after a carriage return, at the start of the line, instead of at the end
                // of what it colours.
                if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
                    line = line.substring(0, line.length() - 1);
                }
                out.write((Ansi.coloured(line) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
            } else {
                pending.write(value);
            }
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        if (pending.size() > 0) {
            // A line the writer never ended: printed as it is, coloured like any other, so nothing is ever withheld.
            out.write((Ansi.coloured(pending.toString(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8));
            pending.reset();
        }
        out.flush();
    }

    /** Wraps a stream with this colouring, for a launcher that wants the whole console to look like it. */
    public static java.io.PrintStream over(OutputStream out) {
        return new java.io.PrintStream(new ColouredConsole(out), true, StandardCharsets.UTF_8);
    }
}
