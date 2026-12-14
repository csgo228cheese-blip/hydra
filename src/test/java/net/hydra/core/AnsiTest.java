package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Colour codes on a server's output.
 *
 * <p>The panel's console is a terminal and wants them; every other place the same text lands wants them
 * gone, because {@code [0m[12:00:00 INFO]} is what a colour code looks like to something that is not a
 * terminal.
 */
class AnsiTest {

    @Test
    void colourAndCursorSequencesGoAway() {
        assertEquals("[12:00:00 INFO]: Done", Ansi.strip("\u001B[0m\u001B[32m[12:00:00 INFO]: Done\u001B[0m"));
        assertEquals("plain", Ansi.strip("\u001B[1m\u001B[41mplain"));
        assertEquals("moved", Ansi.strip("\u001B[2K\u001B[1Gmoved"));
        assertEquals("question", Ansi.strip("\u001B[?25lquestion\u001B[?25h"));
    }

    @Test
    void hyperlinksAndWindowTitlesGoAway() {
        assertEquals("link", Ansi.strip("\u001B]8;;https://example.com\u0007link\u001B]8;;\u0007"));
        assertEquals("title", Ansi.strip("\u001B]0;a title\u0007title"));
    }

    @Test
    void textWithoutSequencesIsUntouched() {
        assertEquals("", Ansi.strip(""));
        assertEquals("plain line", Ansi.strip("plain line"));
        assertEquals(null, Ansi.strip(null));
        assertFalse(Ansi.hasSequences("plain line"));
        assertTrue(Ansi.hasSequences("\u001B[0m"));
    }

    @Test
    void aRealPaperLineComesOutReadable() {
        String raw = "\u001B[32m[22:47:37 INFO]: \u001B[mDone (33.297s)! For help, type \"help\"\u001B[0m";

        assertEquals("[22:47:37 INFO]: Done (33.297s)! For help, type \"help\"", Ansi.strip(raw));
    }
}