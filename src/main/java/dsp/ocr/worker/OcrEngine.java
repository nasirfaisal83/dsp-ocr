package dsp.ocr.worker;

import com.sun.jna.Pointer;
import net.sourceforge.tess4j.ITessAPI.TessBaseAPI;
import net.sourceforge.tess4j.ITessAPI.TessPageSegMode;
import net.sourceforge.tess4j.TessAPI;
import net.sourceforge.tess4j.TesseractException;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentSampleModel;
import java.awt.image.DataBufferByte;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Tesseract OCR through tess4j's {@link TessAPI} (the Tesseract C API).
 *
 * <p>We hand Tesseract raw 8-bit gray pixels ({@code TessBaseAPISetImage}) instead of using tess4j's
 * high-level {@code Tesseract} class: that class converts images through Leptonica bindings that need
 * Leptonica 1.83+, while Ubuntu 24.04 ships 1.82. It is also faster: the engine (and its language model)
 * is initialized once per thread instead of once per image.
 *
 * <p>A Tesseract handle is NOT thread safe, so every worker thread owns its own OcrEngine.
 */
public final class OcrEngine implements AutoCloseable {
    /** Where Linux packages / Homebrew put the language data (the directory holding eng.traineddata). */
    private static final String[] DATA_DIRS = {
            "/usr/share/tesseract-ocr/5/tessdata", "/usr/share/tesseract-ocr/4.00/tessdata",
            "/usr/local/share/tessdata", "/opt/homebrew/share/tessdata", "/usr/share/tessdata"};
    /** Where the native libtesseract lives on Ubuntu (x86/arm) and macOS (Intel/Apple silicon). */
    private static final String[] LIB_DIRS = {
            "/usr/lib/x86_64-linux-gnu", "/usr/lib/aarch64-linux-gnu", "/usr/local/lib", "/opt/homebrew/lib", "/usr/lib"};
    /** Small images are upscaled: Tesseract reads small fonts much better at ~2x. */
    private static final int UPSCALE_BELOW = 1000;
    private static final long MAX_PIXELS = 25_000_000L;

    static {
        configureNativeLibraryPath();
    }

    private final TessAPI api;
    private final TessBaseAPI handle;

    public OcrEngine() {
        api = TessAPI.INSTANCE;
        handle = api.TessBaseAPICreate();
        if (api.TessBaseAPIInit3(handle, findDataPath(), "eng") != 0) {
            api.TessBaseAPIDelete(handle);
            throw new IllegalStateException("Tesseract could not load the English language data");
        }
        api.TessBaseAPISetPageSegMode(handle, TessPageSegMode.PSM_AUTO);
        // web images carry no (or bogus) DPI information; tell Tesseract a sane value
        api.TessBaseAPISetVariable(handle, "user_defined_dpi", "150");
    }

    public String recognize(BufferedImage image) throws TesseractException {
        BufferedImage gray = prepare(image);
        byte[] pixels = ((DataBufferByte) gray.getRaster().getDataBuffer()).getData();
        int bytesPerLine = ((ComponentSampleModel) gray.getSampleModel()).getScanlineStride();
        ByteBuffer buffer = ByteBuffer.allocateDirect(pixels.length);
        buffer.put(pixels).flip();
        api.TessBaseAPISetImage(handle, buffer, gray.getWidth(), gray.getHeight(), 1, bytesPerLine);
        Pointer text = api.TessBaseAPIGetUTF8Text(handle);
        try {
            if (text == null) throw new TesseractException("recognition failed");
            return text.getString(0, "UTF-8").strip();
        } finally {
            if (text != null) api.TessDeleteText(text);
            api.TessBaseAPIClear(handle); // frees the image and results, keeps the loaded model
        }
    }

    /**
     * Flattens transparency onto white (a transparent PNG would otherwise turn black, hiding black text),
     * converts to 8-bit gray and upscales small images.
     */
    static BufferedImage prepare(BufferedImage src) {
        int w = src.getWidth();
        int h = src.getHeight();
        double scale = Math.max(w, h) < UPSCALE_BELOW ? 2.0 : 1.0;
        if ((double) w * h * scale * scale > MAX_PIXELS) {
            scale = Math.sqrt(MAX_PIXELS / ((double) w * h));
        }
        int nw = Math.max(1, (int) Math.round(w * scale));
        int nh = Math.max(1, (int) Math.round(h * scale));

        BufferedImage rgb = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, nw, nh);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();

        BufferedImage gray = new BufferedImage(nw, nh, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D gg = gray.createGraphics();
        gg.drawImage(rgb, 0, 0, null);
        gg.dispose();
        return gray;
    }

    /**
     * Fails fast (at worker start-up) if the native library or the language data is missing.
     * Uses a plain drawn shape, not text: a headless server JRE may have no fonts installed.
     */
    public void selfTest() throws TesseractException {
        BufferedImage img = new BufferedImage(200, 80, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.setColor(Color.BLACK);
        g.fillRect(20, 20, 30, 40);
        g.dispose();
        recognize(img);
    }

    @Override
    public void close() {
        api.TessBaseAPIEnd(handle);
        api.TessBaseAPIDelete(handle);
    }

    static String findDataPath() {
        List<String> candidates = new ArrayList<>();
        String env = System.getenv("TESSDATA_PREFIX");
        if (env != null && !env.isBlank()) {
            candidates.add(env);
            candidates.add(new File(env, "tessdata").getPath());
        }
        candidates.addAll(List.of(DATA_DIRS));
        for (String dir : candidates) {
            if (new File(dir, "eng.traineddata").isFile()) return dir;
        }
        throw new IllegalStateException("Tesseract language data (eng.traineddata) not found; looked in " + candidates);
    }

    private static void configureNativeLibraryPath() {
        if (System.getProperty("jna.library.path") != null) return;
        List<String> existing = new ArrayList<>();
        for (String dir : LIB_DIRS) {
            if (new File(dir).isDirectory()) existing.add(dir);
        }
        System.setProperty("jna.library.path", String.join(File.pathSeparator, existing));
    }
}
