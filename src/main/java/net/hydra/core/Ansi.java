package net.hydra.core;

import java.util.regex.Pattern;

/**
 * Terminal escape sequences, and the one thing this core needs from them.
 *
 * <p>A server is started with {@code -Dterminal.ansi=true} so that it colours its own output: the panel's
 * console is a real terminal and renders those colours. Every other place the same text lands - the log
 * tail the API returns, a file the operator opens, anything they copy and paste - gets the sequences as
 * literal garbage like {@code [0m[12:00:00 INFO]}. So they are removed there, and only there.
 */
public final class Ansi {

    /** Colour, cursor and erase sequences: ESC [ … final byte. */
    private static final Pattern CSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");

    /** Operating-system commands and OSC-8 hyperlinks: ESC ] … BEL or ESC \. */
    private static final Pattern OSC = Pattern.compile("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)");

    /** Other two-byte escapes a terminal might send. */
    private static final Pattern SHORT = Pattern.compile("\u001B[@-Z\\\\-_]");

    private Ansi() {
    }

    /** The text with every terminal sequence removed. */
    public static String strip(String text) {
        if (text == null || text.isEmpty() || text.indexOf('\u001B') < 0) {
            return text;
        }
        String withoutOsc = OSC.matcher(text).replaceAll("");
        String withoutCsi = CSI.matcher(withoutOsc).replaceAll("");
        return SHORT.matcher(withoutCsi).replaceAll("");
    }

    /** True when the text carries at least one terminal sequence, useful for a test. */
    public static boolean hasSequences(String text) {
        return text != null && text.indexOf('\u001B') >= 0;
    }

    // ------------------------------------------------------------------ the core's own colours

    /** The colours a console normally needs: a warning, and something that went wrong. */
    public static final String RESET = "\u001B[0m";
    public static final String RED = "\u001B[31m";
    public static final String YELLOW = "\u001B[33m";

    /** A line's level, which is the only thing about it that decides whether it carries a colour. */
    public enum Kind {
        /** Something went wrong. */
        ERROR,
        /** Something is not as it should be, and whoever it is carries on. */
        WARNING,
        /** Everything else, which is most of a console and is left exactly as it arrived. */
        PLAIN
    }

    /** The level a logger prints: {@code ERROR}, {@code FATAL} or {@code SEVERE}, closed by {@code ]} or {@code :}. */
    private static final Pattern ERROR_LEVEL = Pattern.compile("\\b(ERROR|FATAL|SEVERE)(\\]|:)");

    /** The same for a warning: {@code WARN} and {@code WARNING}. */
    private static final Pattern WARNING_LEVEL = Pattern.compile("\\bWARN(ING)?(\\]|:)");

    /**
     * The kind of a line, read from the level it names.
     *
     * <p>Only a level counts, and only in the shape a logger prints it - {@code [Server thread/ERROR]: …} - so a
     * server's own errors and warnings are what carries a colour and everything else stays plain: this core's own
     * lines, a server's ordinary output, a download making progress. A colour in the console then always means the
     * same thing, and a player who happens to write the word "warn" in chat does not turn his own line yellow.
     */
    public static Kind kindOf(String line) {
        if (line == null || line.isBlank()) {
            return Kind.PLAIN;
        }
        String upper = (line.length() > 200 ? line.substring(0, 200) : line).toUpperCase(java.util.Locale.ROOT);
        if (ERROR_LEVEL.matcher(upper).find()) {
            return Kind.ERROR;
        }
        if (WARNING_LEVEL.matcher(upper).find()) {
            return Kind.WARNING;
        }
        return Kind.PLAIN;
    }

    /** The colour a kind is written in, or nothing at all for the lines that are left alone. */
    public static String colourOf(Kind kind) {
        return switch (kind) {
            case ERROR -> RED;
            case WARNING -> YELLOW;
            case PLAIN -> "";
        };
    }

    /**
     * The line as an operator should see it: coloured when it carries a warning or an error, and untouched
     * otherwise.
     *
     * <p>A line that already carries colour of its own is never touched either: a server this core started colours
     * itself ({@code -Dterminal.ansi=true}), and that colour is the server's - a plugin's prefix, a level of its
     * own - so it is left exactly as it arrived.
     */
    public static String coloured(String line) {
        if (line == null || line.isEmpty() || hasSequences(line)) {
            return line;
        }
        String colour = colourOf(kindOf(line));
        return colour.isEmpty() ? line : colour + line + RESET;
    }
}