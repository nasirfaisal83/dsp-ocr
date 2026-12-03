package dsp.ocr.worker;

/**
 * Diagnostic tool: downloads and OCRs the given image URLs exactly like a worker does, without AWS.
 * <pre>java -cp dsp-ocr.jar dsp.ocr.worker.OcrOnce URL [URL...]</pre>
 */
public final class OcrOnce {
    private OcrOnce() {}

    public static void main(String[] urls) {
        ImageDownloader downloader = new ImageDownloader();
        try (OcrEngine engine = new OcrEngine()) {
            run(engine, downloader, urls);
        }
    }

    private static void run(OcrEngine engine, ImageDownloader downloader, String[] urls) {
        for (String url : urls) {
            long start = System.nanoTime();
            try {
                String text = engine.recognize(ImageDownloader.decode(downloader.download(url)));
                System.out.printf("OK   %s (%d ms)%n%s%n%n", url, (System.nanoTime() - start) / 1_000_000, text);
            } catch (Exception e) {
                System.out.printf("FAIL %s -> %s%n%n", url, Worker.describe(e));
            }
        }
    }
}
