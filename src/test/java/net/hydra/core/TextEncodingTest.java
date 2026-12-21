package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The character sets the file editor reads and writes.
 *
 * <p>Two things must never happen: a file written in one character set shown or saved as another one, and text
 * saved with characters silently replaced by question marks. Both are refused with the reason instead.
 */
class TextEncodingTest {

    @Test
    void nothingNamedMeansUtf8() {
        assertEquals(TextEncoding.UTF_8, TextEncoding.parse(null));
        assertEquals(TextEncoding.UTF_8, TextEncoding.parse(""));
        assertEquals(TextEncoding.UTF_8, TextEncoding.parse("  "));
    }

    @Test
    void anEncodingIsNamedByItsIdWithoutRegardToCase() {
        assertEquals(TextEncoding.WINDOWS_1251, TextEncoding.parse("Windows-1251"));
        assertEquals(TextEncoding.KOI8_R, TextEncoding.parse(" koi8-r "));
        assertEquals(TextEncoding.UTF_8_BOM, TextEncoding.parse("utf-8-bom"));
    }

    @Test
    void anUnknownEncodingIsRefusedWithTheOnesThatExist() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TextEncoding.parse("cp1251"));

        assertTrue(error.getMessage().contains("windows-1251"), error.getMessage());
        assertTrue(error.getMessage().contains("utf-8"), error.getMessage());
    }

    @Test
    void asciiHoldsOnlyTheSevenBitCharacters() throws IOException {
        assertEquals(TextEncoding.ASCII, TextEncoding.parse("ASCII"));
        assertEquals("motd=hi", TextEncoding.ASCII.decode(TextEncoding.ASCII.encode("motd=hi")));

        TextEncoding.EncodingException text = assertThrows(TextEncoding.EncodingException.class,
                () -> TextEncoding.ASCII.encode("motd=Привет"));
        assertTrue(text.getMessage().contains("cannot store"), text.getMessage());

        TextEncoding.EncodingException bytes = assertThrows(TextEncoding.EncodingException.class,
                () -> TextEncoding.ASCII.decode("Привет".getBytes(Charset.forName("windows-1251"))));
        assertTrue(bytes.getMessage().contains("not valid ASCII"), bytes.getMessage());
    }

    @Test
    void windows1251RoundTripsCyrillic() throws IOException {
        String text = "motd=Привет, мир\n";

        byte[] bytes = TextEncoding.WINDOWS_1251.encode(text);

        assertEquals(text, TextEncoding.WINDOWS_1251.decode(bytes));
        assertArrayEquals(text.getBytes(Charset.forName("windows-1251")), bytes);
    }

    @Test
    void bytesOfAnotherCharacterSetAreRefusedRatherThanReplaced() throws IOException {
        byte[] cp1251 = "Привет".getBytes(Charset.forName("windows-1251"));

        TextEncoding.EncodingException error = assertThrows(TextEncoding.EncodingException.class,
                () -> TextEncoding.UTF_8.decode(cp1251));

        assertTrue(error.getMessage().contains("not valid UTF-8"), error.getMessage());
        assertTrue(error.getMessage().contains("character set"), error.getMessage());
    }

    @Test
    void aCharacterTheCharacterSetCannotHoldIsRefusedByName() {
        TextEncoding.EncodingException error = assertThrows(TextEncoding.EncodingException.class,
                () -> TextEncoding.WINDOWS_1251.encode("hello \uD83D\uDE00"));

        assertTrue(error.getMessage().contains("cannot store"), error.getMessage());
        assertTrue(error.getMessage().contains("UTF-8"), error.getMessage());
        assertTrue(error.getMessage().contains("\uD83D\uDE00"), error.getMessage());
    }

    @Test
    void aBomIsWrittenOnlyWhenTheNameSaysSoAndNeverShown() throws IOException {
        byte[] withBom = TextEncoding.UTF_8_BOM.encode("motd=hi");
        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'm', 'o', 't', 'd', '=', 'h', 'i'},
                withBom);
        assertEquals("motd=hi", TextEncoding.UTF_8_BOM.decode(withBom));
        assertEquals("motd=hi", TextEncoding.UTF_8.decode(withBom), "a UTF-8 file with a BOM opens in the default");

        byte[] plain = TextEncoding.UTF_8.encode("motd=hi");
        assertEquals('m', plain[0], "plain UTF-8 has no byte order mark");
    }

    @Test
    void utf16DropsItsBomOnTheWayIn() throws IOException {
        byte[] le = "motd=Привет".getBytes(StandardCharsets.UTF_16LE);
        byte[] withBom = new byte[le.length + 2];
        withBom[0] = (byte) 0xFF;
        withBom[1] = (byte) 0xFE;
        System.arraycopy(le, 0, withBom, 2, le.length);

        assertEquals("motd=Привет", TextEncoding.UTF_16LE.decode(withBom));
        assertEquals("motd=Привет", TextEncoding.UTF_16BE.decode("motd=Привет".getBytes(StandardCharsets.UTF_16BE)));
    }
}
