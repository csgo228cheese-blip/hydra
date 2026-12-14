package net.hydra.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/**
 * A QR code that merely looks like a QR code is worse than none: the operator scans it, the app rejects
 * it, and nobody knows why. So every test here decodes the image back and compares the text.
 */
class QrCodesTest {

    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    /** Decodes the data URI back into an image. */
    private static BufferedImage imageOf(String dataUri) throws Exception {
        String base64 = dataUri.substring(dataUri.indexOf(',') + 1);
        return ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64)));
    }

    /** ZXing can read a luminance source; the JDK cannot hand it one without the optional jar. */
    private static final class RasterLuminance extends LuminanceSource {
        private final byte[] pixels;

        RasterLuminance(BufferedImage image) {
            super(image.getWidth(), image.getHeight());
            this.pixels = new byte[image.getWidth() * image.getHeight()];
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int rgb = image.getRGB(x, y);
                    int grey = (((rgb >> 16) & 0xff) + ((rgb >> 8) & 0xff) + (rgb & 0xff)) / 3;
                    pixels[y * image.getWidth() + x] = (byte) grey;
                }
            }
        }

        @Override
        public byte[] getRow(int y, byte[] row) {
            int width = getWidth();
            byte[] target = row != null && row.length >= width ? row : new byte[width];
            System.arraycopy(pixels, y * width, target, 0, width);
            return target;
        }

        @Override
        public byte[] getMatrix() {
            return pixels;
        }
    }

    @Test
    void theDataUriIsAPngOfTheRequestedSize() throws Exception {
        String uri = QrCodes.pngDataUri("hello", 200);

        assertTrue(uri.startsWith("data:image/png;base64,"), uri.substring(0, 40));
        byte[] png = Base64.getDecoder().decode(uri.substring(uri.indexOf(',') + 1));
        assertArrayEquals(PNG_MAGIC, java.util.Arrays.copyOf(png, PNG_MAGIC.length), "it has to be a PNG");

        BufferedImage image = imageOf(uri);
        assertEquals(200, image.getWidth());
        assertEquals(200, image.getHeight());
    }

    @Test
    void anOtpauthUriScansBackToExactlyTheSameText() throws Exception {
        String uri = Totp.otpauthUri("HYDRA", "operator", Totp.randomSecret());

        BufferedImage image = imageOf(QrCodes.pngDataUri(uri));

        Result decoded = new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RasterLuminance(image))));
        assertEquals(uri, decoded.getText(),
                "what an authenticator app reads must be the URI we meant to show");
    }

    @Test
    void aLongUriStillFitsAndStillScans() throws Exception {
        String uri = Totp.otpauthUri("HYDRA: yet another minecraft panel", "someone.with.a.long.name", Totp.randomSecret());

        BufferedImage image = imageOf(QrCodes.pngDataUri(uri));
        Result decoded = new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RasterLuminance(image))));
        assertEquals(uri, decoded.getText());
    }

    @Test
    void theDefaultSizeIsUsableOnAScreen() {
        assertEquals(240, QrCodes.DEFAULT_SIZE);
    }
}