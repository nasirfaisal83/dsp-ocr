package dsp.ocr.worker;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;

/** Downloads and decodes one image. Thread safe (the JDK HttpClient is shared by all worker threads). */
public final class ImageDownloader {
    static final int MAX_BYTES = 20 * 1024 * 1024;
    static final int MAX_ATTEMPTS = 3;
    static final long MAX_DECODED_PIXELS = 100_000_000L;
    private static final Map<Integer, String> REASONS = Map.of(
            400, "Bad Request", 401, "Unauthorized", 403, "Forbidden", 404, "Not Found", 410, "Gone",
            429, "Too Many Requests", 500, "Internal Server Error", 502, "Bad Gateway",
            503, "Service Unavailable", 504, "Gateway Timeout");

    /** An expected, user-facing failure (its message is the "short description" in the output). */
    public static final class ImageException extends IOException {
        final boolean transientFailure;
        public ImageException(String message) { this(message, false); }
        ImageException(String message, boolean transientFailure) {
            super(message);
            this.transientFailure = transientFailure;
        }
    }

    public record Download(byte[] bytes, String contentType) {}

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)          // some old servers break on the h2c upgrade header
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)   // follows http->https, never https->http
            .build();

    /** Transient problems (timeouts, resets, 429/5xx) are retried; permanent ones (404, bad host) are not. */
    public Download download(String url) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return downloadOnce(url);
            } catch (IOException e) {
                if (attempt >= MAX_ATTEMPTS || !isTransient(e)) throw e;
                Thread.sleep(1000L * attempt);
            }
        }
    }

    static boolean isTransient(IOException e) {
        if (e instanceof ImageException) return ((ImageException) e).transientFailure;
        if (e instanceof java.net.UnknownHostException) return false;
        return true; // connect/read timeouts, connection reset, broken stream...
    }

    private Download downloadOnce(String url) throws IOException, InterruptedException {
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            throw new ImageException("Invalid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null) {
            throw new ImageException("Invalid URL (only http/https are supported)");
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) dsp-ocr-worker/1.0")
                .header("Accept", "image/*,*/*;q=0.8")
                .GET().build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status < 200 || status > 299) {
                throw new ImageException("HTTP " + status + " " + REASONS.getOrDefault(status, "error"),
                        status == 429 || status >= 500);
            }
            byte[] bytes = body.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new ImageException("Image is larger than 20 MB");
            if (bytes.length == 0) throw new ImageException("Empty response");
            return new Download(bytes, response.headers().firstValue("Content-Type").orElse("unknown"));
        }
    }

    /** Decodes PNG/JPEG/GIF/BMP; rejects non-images and "decompression bombs" before allocating them. */
    public static BufferedImage decode(Download download) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(download.bytes()))) {
            Iterator<ImageReader> readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) {
                throw new ImageException("Not a supported image (content type: " + download.contentType() + ")");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_DECODED_PIXELS) {
                    throw new ImageException("Image dimensions too large (" + reader.getWidth(0) + "x" + reader.getHeight(0) + ")");
                }
                BufferedImage image = reader.read(0);
                if (image == null) throw new ImageException("Could not decode image");
                return image;
            } finally {
                reader.dispose();
            }
        }
    }
}
