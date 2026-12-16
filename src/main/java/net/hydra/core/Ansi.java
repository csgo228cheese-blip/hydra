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

    /** The colours this core writes its own lines in. A terminal is what reads them. */
    public static final String RESET = "\u001B[0m";
    public static final String RED = "\u001B[31m";
    public static final String GREEN = "\u001B[32m";
    public static final String YELLOW = "\u001B[33m";
    public static final String CYAN = "\u001B[36m";
    public static final String GREY = "\u001B[90m";

    /** What an operator is looking at, which is what decides its colour. */
    public enum Kind {
        /** Something went wrong and somebody has to act. */
        ERROR,
        /** Something is not as it should be, and the core carries on. */
        WARNING,
        /** Something finished, or answered the question it was asked. */
        SUCCESS,
        /** A detail of work in progress: this core's own lines among a server's. */
        NOTE,
        /** Nothing worth colouring: the bulk of a console. */
        PLAIN
    }

    /**
     * The kind of a line, read from the words it carries.
     *
     * <p>Two shapes share one console: this core's own {@code [hydra] …} lines, and a server's
     * {@code [12:00:00] [Server thread/INFO]: …} lines. One classifier for both is what makes an error red wherever
     * it came from, which is the whole point of colour in a console nobody reads line by line.
     */
    public static Kind kindOf(String line) {
        if (line == null || line.isBlank()) {
            return Kind.PLAIN;
        }
        String upper = (line.length() > 200 ? line.substring(0, 200) : line).toUpperCase(java.util.Locale.ROOT);
        if (upper.contains("ERROR") || upper.contains("FATAL") || upper.contains("COULD NOT")
                || upper.contains("FAILED") || upper.contains("REFUSED") || upper.contains("EXCEPTION")) {
            return Kind.ERROR;
        }
        if (upper.contains("WARN") || upper.contains("DID NOT") || upper.contains("INTERRUPTED")
                || upper.contains("IS MISSING") || upper.contains("NOT RUNNING")) {
            return Kind.WARNING;
        }
        if (upper.contains("READY") || upper.contains("SUCCEEDED") || upper.contains("TOOK THE PANEL OVER")
                || upper.contains("IS THE NEWEST") || upper.contains("DONE")) {
            return Kind.SUCCESS;
        }
        if (upper.contains("[HYDRA]")) {
            return Kind.NOTE;
        }
        return Kind.PLAIN;
    }

    /** The colour a kind is written in, or nothing at all for the lines that are left alone. */
    public static String colourOf(Kind kind) {
        return switch (kind) {
            case ERROR -> RED;
            case WARNING -> YELLOW;
            case SUCCESS -> GREEN;
            case NOTE -> GREY;
            case PLAIN -> "";
        };
    }

    /**
     * The line as an operator should see it: coloured by what it is, unless it already carries colour of its own.
     *
     * <p>A server this core started colours itself ({@code -Dterminal.ansi=true}): that colour is the server's, a
     * plugin's prefix or a level of its own, and it is left exactly as it arrived. A line that arrives plain - this
     * core's own, or a server's own log read back after an update - is coloured here.
     */
    public static String coloured(String line) {
        if (line == null || line.isEmpty() || hasSequences(line)) {
            return line;
        }
        String colour = colourOf(kindOf(line));
        return colour.isEmpty() ? line : colour + line + RESET;
    }
}