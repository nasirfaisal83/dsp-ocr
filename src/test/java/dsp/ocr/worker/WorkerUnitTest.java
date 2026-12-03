package dsp.ocr.worker;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerUnitTest {

    @Test
    void shortErrorDescriptions() {
        assertEquals("HTTP 404 Not Found", Worker.describe(new ImageDownloader.ImageException("HTTP 404 Not Found")));
        assertEquals("Unknown host: ct.mob0.com", Worker.describe(new UnknownHostException("ct.mob0.com")));
        assertTrue(Worker.describe(new RuntimeException("x".repeat(500))).length() <= 200);
    }

    @Test
    void workerStopsOnlyWhenItsManagerInstanceIsGone() {
        assertTrue(Worker.managerGone(java.util.Optional.empty()));          // EC2 no longer knows it
        assertTrue(Worker.managerGone(java.util.Optional.of("terminated")));
        assertTrue(Worker.managerGone(java.util.Optional.of("shutting-down")));
        assertTrue(Worker.managerGone(java.util.Optional.of("stopped")));
        assertFalse(Worker.managerGone(java.util.Optional.of("running")));  // e.g. only its JVM restarts
        assertFalse(Worker.managerGone(java.util.Optional.of("pending")));
        assertTrue(Worker.watchesManager("i-0d0af6d7d0f648988"));
        assertFalse(Worker.watchesManager("dev"));                          // local run: nothing to watch
    }

    @Test
    void rejectsNonImagesAndBadUrls() throws Exception {
        var html = new ImageDownloader.Download("<html>parked domain</html>".getBytes(StandardCharsets.UTF_8), "text/html");
        var e = assertThrows(ImageDownloader.ImageException.class, () -> ImageDownloader.decode(html));
        assertTrue(e.getMessage().contains("text/html"));
        assertThrows(ImageDownloader.ImageException.class, () -> new ImageDownloader().download("ftp://x/y.png"));
        assertThrows(ImageDownloader.ImageException.class, () -> new ImageDownloader().download("not a url"));
    }

    @Test
    void onlyTransientDownloadErrorsAreRetried() {
        assertTrue(ImageDownloader.isTransient(new java.net.http.HttpConnectTimeoutException("timeout")));
        assertTrue(ImageDownloader.isTransient(new java.io.IOException("Connection reset")));
        assertTrue(ImageDownloader.isTransient(new ImageDownloader.ImageException("HTTP 503 Service Unavailable", true)));
        assertTrue(!ImageDownloader.isTransient(new ImageDownloader.ImageException("HTTP 404 Not Found")));
        assertTrue(!ImageDownloader.isTransient(new UnknownHostException("nowhere.example")));
    }

    @Test
    void transparentImagesAreFlattenedOnWhiteAndSmallOnesUpscaled() {
        BufferedImage transparent = new BufferedImage(100, 50, BufferedImage.TYPE_INT_ARGB);
        BufferedImage prepared = OcrEngine.prepare(transparent);
        assertEquals(200, prepared.getWidth());
        assertEquals(BufferedImage.TYPE_BYTE_GRAY, prepared.getType());
        assertEquals(0xFFFFFFFF, prepared.getRGB(10, 10)); // white, not black
    }

    /** Real OCR: needs a native Tesseract installation (skipped otherwise). */
    @Test
    void recognizesRenderedText() throws Exception {
        OcrEngine engine;
        try {
            engine = new OcrEngine();
            engine.selfTest();
        } catch (Throwable t) {
            Assumptions.abort("Tesseract not available: " + t);
            return;
        }
        BufferedImage img = new BufferedImage(900, 160, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 900, 160);
        g.setColor(Color.BLACK);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 64));
        g.drawString("CLOUD OCR 2026", 40, 105);
        g.dispose();
        // go through PNG encoding + decoding like a downloaded image
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        BufferedImage decoded = ImageDownloader.decode(new ImageDownloader.Download(png.toByteArray(), "image/png"));
        String text = engine.recognize(decoded);
        engine.close();
        assertTrue(text.contains("CLOUD OCR 2026"), "got: " + text);
    }
}
