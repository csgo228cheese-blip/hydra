package net.hydra.core;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;

/**
 * The QR code an authenticator app scans.
 *
 * <p>Rendered as a PNG in memory and handed to the browser as a data URI, which is the shape the panel's
 * account screen expects. No file, no temporary directory, nothing left on disk - and the image is
 * decoded back in the tests, because a QR code that only looks right is worthless.
 */
public final class QrCodes {

    /** Big enough for a phone camera to read from a screen, small enough to sit in a card. */
    public static final int DEFAULT_SIZE = 240;

    private QrCodes() {
    }

    /** A {@code data:image/png;base64,…} URI for the given text. */
    public static String pngDataUri(String content, int size) {
        try {
            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size);
            BufferedImage image = new BufferedImage(matrix.getWidth(), matrix.getHeight(),
                    BufferedImage.TYPE_BYTE_BINARY);
            for (int y = 0; y < matrix.getHeight(); y++) {
                for (int x = 0; x < matrix.getWidth(); x++) {
                    image.setRGB(x, y, matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                }
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(image, "png", bytes);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (WriterException | IOException e) {
            throw new IllegalArgumentException("this text cannot be drawn as a QR code: " + e.getMessage(), e);
        }
    }

    public static String pngDataUri(String content) {
        return pngDataUri(content, DEFAULT_SIZE);
    }
}