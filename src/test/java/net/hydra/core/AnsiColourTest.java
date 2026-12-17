package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * What a colour in the console means: a warning is yellow, an error is red, and nothing else is coloured at all.
 *
 * <p>Most of a console is ordinary - a server's own output, this core's own lines, a download making progress - and
 * it stays exactly as it arrived, so that a colour always means the same thing wherever it came from. A line that
 * already carries colour is a server's own and is never touched: that colour is a plugin's, a level's, or a hover,
 * and it is exactly what the operator asked to see.
 */
class AnsiColourTest {

    @Test
    void anErrorLevelIsRed() {
        assertEquals(Ansi.Kind.ERROR, Ansi.kindOf("[12:00:00] [Server thread/ERROR]: Could not pass event"));
        assertEquals(Ansi.Kind.ERROR, Ansi.kindOf("[12:00:00] [Server thread/FATAL]: The server has crashed"));
        assertTrue(Ansi.coloured("[12:00:00] [Server thread/ERROR]: Could not pass event").startsWith(Ansi.RED));
    }

    @Test
    void aWarningLevelIsYellow() {
        assertEquals(Ansi.Kind.WARNING, Ansi.kindOf("[12:00:00] [Server thread/WARN]: Can't keep up"));
        assertEquals(Ansi.Kind.WARNING, Ansi.kindOf("[12:00:00] [Server thread/WARNING]: late"));
        assertTrue(Ansi.coloured("[12:00:00] [Server thread/WARN]: Can't keep up").startsWith(Ansi.YELLOW));
    }

    /**
     * Everything an operator reads most of the time is left exactly as it is.
     *
     * <p>This core's own lines always are, including the ones that report something going wrong: they name no level,
     * and a console where a failure glows red while a download and an install proceed in white is a console whose
     * colours can be trusted.
     */
    @Test
    void everythingElseIsLeftAlone() {
        for (String line : new String[] {
                "[hydra] version 1.1.2 is running; v1.1.3 is published: installing it",
                "[hydra] downloading https://github.com/example/hydra/releases/download/v1.1.3/core.jar",
                "[hydra] the release could not be downloaded: HTTP connect timed out; nothing was changed",
                "[hydra] the core keeps running as it is",
                "[hydra] checking example/hydra for a newer release",
                "[hydra] version 1.1.3 is the newest release",
                "[hydra] the install of Paper 26.3 failed: no space left",
                "[12:00:00] [Server thread/INFO]: Done (26.559s)! For help, type \"help\"",
                "[12:00:00] [Server thread/INFO]: Preparing spawn area: 42%"}) {
            assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf(line), line);
            assertEquals(line, Ansi.coloured(line), line);
            assertFalse(Ansi.hasSequences(Ansi.coloured(line)), line);
        }
    }

    /** A word that merely starts like a level is a word: a player called Warner is not a warning. */
    @Test
    void aLevelIsAWordOfItsOwn() {
        assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf("[12:00:00] [Server thread/INFO]: <Warner> warn me later"));
        assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf("[12:00:00] [Server thread/INFO]: <Warner> hello"));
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
        assertEquals(Ansi.Kind.PLAIN, Ansi.kindOf("   "));
    }

    @Test
    void theColouredConsoleColoursOnlyTheLevelsAndLeavesTheCharactersOfANameAlone() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream stream = ColouredConsole.over(out);

        stream.println("[12:00:00] [Server thread/ERROR]: Could not pass event");
        stream.println("[12:00:00] [Server thread/INFO]: Игрок Утюг зашёл на сервер");
        stream.flush();

        String written = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(written.contains(Ansi.RED + "[12:00:00] [Server thread/ERROR]: Could not pass event"
                + Ansi.RESET), written);
        assertTrue(written.contains("Игрок Утюг"), "a name survives the colouring: " + written);
        assertTrue(written.contains("[12:00:00] [Server thread/INFO]: Игрок Утюг"), written);
        assertEquals(written.indexOf("[12:00:00] [Server thread/INFO]"),
                written.lastIndexOf("[12:00:00] [Server thread/INFO]"),
                "the ordinary line is written once, uncoloured: " + written);
    }

    /**
     * A line this core writes is finished, so a core relaying it does not colour it a second time.
     *
     * <p>The keeper a handover leaves behind is an older build than the core it relays, and its own idea of what
     * deserves a colour is applied to any line that arrives plain: that is how ordinary lines came back grey and
     * green after an update. A finished line carries its reset, which is what makes a second pass leave it alone.
     */
    @Test
    void aLineThisCoreWritesIsFinishedWithAReset() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream stream = ColouredConsole.over(out);

        stream.println("[hydra] version 1.1.4 is the newest release");
        stream.flush();

        assertEquals("[hydra] version 1.1.4 is the newest release" + Ansi.RESET + System.lineSeparator(),
                out.toString(java.nio.charset.StandardCharsets.UTF_8));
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

        stream.println("[12:00:00] [Server thread/ERROR]: the install failed");
        stream.flush();

        assertEquals(Ansi.RED + "[12:00:00] [Server thread/ERROR]: the install failed" + Ansi.RESET
                + System.lineSeparator(), out.toString(java.nio.charset.StandardCharsets.UTF_8));
    }
}
