package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The core's own colours, and the line a server wrote for itself.
 *
 * <p>One classifier serves both shapes that share a console - this core's {@code [hydra] …} lines and a server's own
 * {@code [12:00:00] [Server thread/INFO]: …} - because the point of colour is that an error is red wherever it came
 * from. A line that already carries colour is a server's own and is never touched: that colour is a plugin's, a
 * level's, or a hover, and it is exactly what the operator asked to see.
 */
class AnsiColourTest {

    @Test
    void whatWentWrongIsRed() {
        assertEquals(Ansi.Kind.ERROR, Ansi.kindOf("[hydra] the release could not be downloaded"));
        assertEquals(Ansi.Kind.ERROR, Ansi.kindOf("[hydra] the install of Paper 26.3 failed: no space left"));
        assertEquals(Ansi.Kind.ERROR, Ansi.kindOf("[12:00:00] [Server thread/ERROR]: Could not pass event"));
        assertTrue(Ansi.coloured("[hydra] the install failed").startsWith(Ansi.RED));
    }

    @Test
    void whatIsNotAsItShouldBeIsYellow() {
        assertEquals(Ansi.Kind.WARNING, Ansi.kindOf("[hydra] the update check did not answer"));
        assertEquals(Ansi.Kind.WARNING, Ansi.kindOf("[12:00:00] [Server thread/WARN]: Can't keep up"));
        assertTrue(Ansi.coloured("[hydra] server jar <server.jar> is missing").startsWith(Ansi.YELLOW));
    }

    @Test
    void whatFinishedIsGreen() {
        assertEquals(Ansi.Kind.SUCCESS, Ansi.kindOf("[hydra] the core update to v1.1.1 succeeded"));
        assertEquals(Ansi.Kind.SUCCESS, Ansi.kindOf("[12:00:00] [Server thread/INFO]: Done (26.559s)!"));
        assertEquals(Ansi.Kind.SUCCESS, Ansi.kindOf("[hydra] version 1.1.1 is the newest release"));
    }

    @Test
    void thisCoresOwnLinesAreGreySoAServersStandOut() {
        assertEquals(Ansi.Kind.NOTE, Ansi.kindOf("[hydra] asked 3 process(es) to stop"));
        assertTrue(Ansi.coloured("[hydra] downloading the server jar").startsWith(Ansi.GREY));
    }

    @Test
    void theBulkOfAConsoleIsLeftAlone() {
        assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf("[12:00:00] [Server thread/INFO]: Preparing spawn area: 42%"));
        assertEquals("[12:00:00] [Server thread/INFO]: Preparing spawn area: 42%",
                Ansi.coloured("[12:00:00] [Server thread/INFO]: Preparing spawn area: 42%"));
        assertFalse(Ansi.hasSequences(Ansi.coloured("[12:00:00] [Server thread/INFO]: Loading properties")));
    }

    @Test
    void aLineThatIsAlreadyColouredIsNeverTouched() {
        String coloured = Ansi.RED + "[Essentials] a plugin's own red" + Ansi.RESET;

        assertEquals(coloured, Ansi.coloured(coloured), "that colour is the server's, not ours to replace");
        assertTrue(Ansi.hasSequences(Ansi.coloured(coloured)));
    }

    @Test
    void anEmptyLineIsNotAColour() {
        assertEquals("", Ansi.coloured(""));
        assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf(""));
        assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf(null));
    }

    @Test
    void theColouredConsoleColoursPerLineAndLeavesTheCharactersOfANameAlone() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream stream = ColouredConsole.over(out);

        stream.println("[hydra] the install failed");
        stream.println("[12:00:00] [Server thread/INFO]: Игрок Утюг зашёл на сервер");
        stream.flush();

        String written = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(written.contains(Ansi.RED + "[hydra] the install failed"), written);
        assertTrue(written.contains("Игрок Утюг"), "a name survives the colouring: " + written);
        assertTrue(written.contains(Ansi.RESET), written);
    }

    /**
     * A line ending belongs to the line, not to the text: what the colour resets is the text.
     *
     * <p>A {@code println} on Windows hands the stream {@code text + "\r\n"} in one write, and a reset written
     * after that carriage return lands at the beginning of the line it was meant to end.
     */
    @Test
    void aLineEndingIsNotPartOfTheColouredText() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream stream = ColouredConsole.over(out);

        stream.println("[hydra] the install failed");
        stream.flush();

        assertEquals(Ansi.RED + "[hydra] the install failed" + Ansi.RESET + System.lineSeparator(),
                out.toString(java.nio.charset.StandardCharsets.UTF_8));
    }
}