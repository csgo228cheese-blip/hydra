package net.hydra.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

/**
 * Builds tar archives for tests, so the tar reader can be exercised without a tar binary and without
 * downloading a JDK. The format is small enough to write by hand: a 512-byte header, the content padded
 * to a block, two zero blocks at the end.
 */
public final class TarFixtures {

    /** One entry: a file with content, or a directory. */
    public record Entry(String name, byte[] content, boolean directory) {

        public static Entry file(String name, String content) {
            return new Entry(name, content.getBytes(StandardCharsets.UTF_8), false);
        }

        public static Entry directory(String name) {
            return new Entry(name.endsWith("/") ? name : name + "/", new byte[0], true);
        }
    }

    private TarFixtures() {
    }

    /** A gzipped tar containing the entries, written to {@code target}. */
    public static Path write(Path target, Entry... entries) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (Entry entry : entries) {
            raw.write(header(entry));
            if (!entry.directory()) {
                raw.write(entry.content());
                int padding = (512 - (entry.content().length % 512)) % 512;
                raw.write(new byte[padding]);
            }
        }
        raw.write(new byte[1024]);
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(target))) {
            raw.writeTo(out);
        }
        return target;
    }

    private static byte[] header(Entry entry) {
        byte[] block = new byte[512];
        put(block, 0, entry.name());
        put(block, 100, "0000755\0");
        put(block, 108, "0000000\0");
        put(block, 116, "0000000\0");
        put(block, 124, String.format("%011o", entry.content().length));
        put(block, 136, "00000000000");
        // The checksum is computed with the field itself filled with spaces.
        for (int i = 148; i < 156; i++) {
            block[i] = ' ';
        }
        block[156] = (byte) (entry.directory() ? '5' : '0');
        put(block, 257, "ustar\0");
        put(block, 263, "00");
        long checksum = 0;
        for (byte value : block) {
            checksum += value & 0xff;
        }
        put(block, 148, String.format("%06o\0 ", checksum));
        return block;
    }

    private static void put(byte[] block, int offset, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, block, offset, Math.min(bytes.length, block.length - offset));
    }
}