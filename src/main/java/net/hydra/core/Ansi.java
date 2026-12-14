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
}