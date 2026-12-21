package net.hydra.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The character set a text file is read and written in.
 *
 * <p>The editor in the panel speaks text: the core sends it what the file's bytes decode to and receives back
 * text to encode. The browser always sends UTF-8, so a file in any other character set has to be named -
 * otherwise a Windows-1251 config is shown as mojibake and saved as double-encoded UTF-8. UTF-8 is the default
 * because most files are, and a file that is not is refused with the reason instead of being mangled.
 *
 * <p>Both directions are strict: a byte that does not belong to the character set is an error, and a character
 * the character set cannot hold is an error. Writing '?' in its place is exactly the corruption this class
 * exists to prevent.
 */
public enum TextEncoding {

    UTF_8("utf-8", "UTF-8", StandardCharsets.UTF_8, false),
    UTF_8_BOM("utf-8-bom", "UTF-8 with BOM", StandardCharsets.UTF_8, true),
    ASCII("ascii", "ASCII", StandardCharsets.US_ASCII, false),
    WINDOWS_1251("windows-1251", "Windows-1251", Charset.forName("windows-1251"), false),
    WINDOWS_1252("windows-1252", "Windows-1252", Charset.forName("windows-1252"), false),
    ISO_8859_1("iso-8859-1", "ISO-8859-1", StandardCharsets.ISO_8859_1, false),
    KOI8_R("koi8-r", "KOI8-R", Charset.forName("KOI8-R"), false),
    IBM866("ibm866", "IBM866", Charset.forName("IBM866"), false),
    UTF_16LE("utf-16le", "UTF-16 LE", StandardCharsets.UTF_16LE, false),
    UTF_16BE("utf-16be", "UTF-16 BE", StandardCharsets.UTF_16BE, false);

    /** The encoding a request asked for by name. */
    public static final TextEncoding DEFAULT = UTF_8;

    /** Bytes that do not decode to text in the chosen character set. */
    public static final class EncodingException extends IOException {
        private static final long serialVersionUID = 1L;

        EncodingException(String message) {
            super(message);
        }
    }

    private final String id;
    private final String label;
    private final Charset charset;
    private final boolean bom;

    TextEncoding(String id, String label, Charset charset, boolean bom) {
        this.id = id;
        this.label = label;
        this.charset = charset;
        this.bom = bom;
    }

    /** The name the API takes, such as {@code windows-1251}. */
    public String id() {
        return id;
    }

    /** The name a person reads in the editor, such as {@code Windows-1251}. */
    public String label() {
        return label;
    }

    /**
     * Reads the encoding a request asked for. Nothing named means UTF-8, which is what every request that did
     * not choose carries.
     *
     * @throws IllegalArgumentException for a name this core cannot write, with the names it can
     */
    public static TextEncoding parse(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT;
        }
        String wanted = value.trim().toLowerCase(Locale.ROOT);
        for (TextEncoding candidate : values()) {
            if (candidate.id.equals(wanted)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("unknown encoding <" + value + ">; the editor can use " + known());
    }

    private static String known() {
        List<String> ids = new ArrayList<>();
        for (TextEncoding candidate : values()) {
            ids.add(candidate.id);
        }
        return String.join(", ", ids);
    }

    /**
     * Decodes the file's bytes. A byte order mark at the start is removed rather than shown as a character,
     * because the editor would otherwise put an invisible U+FEFF at the start of every line it saves.
     */
    public String decode(byte[] bytes) throws EncodingException {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(withoutBom(bytes))).toString();
        } catch (CharacterCodingException e) {
            throw new EncodingException("this file is not valid " + label
                    + "; it was written in another character set - choose the one it was saved with ("
                    + known() + ")");
        }
    }

    /** Encodes the editor's text into the file's bytes, adding a byte order mark only where the name says so. */
    public byte[] encode(String text) throws EncodingException {
        CharsetEncoder encoder = charset.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer encoded;
        try {
            encoded = encoder.encode(CharBuffer.wrap(text));
        } catch (CharacterCodingException e) {
            throw new EncodingException("this text contains characters " + label + " cannot store: "
                    + unencodable(text) + "; save the file as UTF-8 instead");
        }
        byte[] body = new byte[encoded.remaining()];
        encoded.get(body);
        if (!bom) {
            return body;
        }
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        return withBom;
    }

    private byte[] withoutBom(byte[] bytes) {
        if (this == UTF_8 || this == UTF_8_BOM) {
            if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB
                    && (bytes[2] & 0xFF) == 0xBF) {
                return Arrays.copyOfRange(bytes, 3, bytes.length);
            }
            return bytes;
        }
        if (this == UTF_16LE && bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return Arrays.copyOfRange(bytes, 2, bytes.length);
        }
        if (this == UTF_16BE && bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return Arrays.copyOfRange(bytes, 2, bytes.length);
        }
        return bytes;
    }

    /** Up to five characters of the text that this character set cannot hold, for the refusal's message. */
    private String unencodable(String text) {
        CharsetEncoder probe = charset.newEncoder();
        List<String> found = new ArrayList<>();
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            String one = new String(Character.toChars(codePoint));
            if (!probe.canEncode(one) && !found.contains(one)) {
                found.add(one);
                if (found.size() == 5) {
                    break;
                }
            }
            index += Character.charCount(codePoint);
        }
        return found.isEmpty() ? "characters outside its range" : String.join(" ", found);
    }
}
