package dsp.ocr.local;

import dsp.ocr.common.Config;
import dsp.ocr.common.S3Ops;
import dsp.ocr.LocalApp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Makes sure the EC2 nodes can download this exact build of the application. */
public final class LocalSupport {
    private static final Logger log = LoggerFactory.getLogger(LocalSupport.class);

    private LocalSupport() {}

    /**
     * Uploads the jar we are running from to the private bucket when S3 does not hold this build yet
     * (compared by SHA-256), so "java -jar dsp-ocr.jar ..." is the only command a user needs.
     */
    public static void publishJar(S3Ops s3) throws IOException {
        Path jar = ownJar();
        if (jar != null) {
            boolean uploaded = s3.uploadIfChanged(Config.JAR_KEY, jar);
            log.info(uploaded ? "Uploaded application jar to s3://{}/{}" : "Application jar on s3://{}/{} is up to date",
                    s3.bucket(), Config.JAR_KEY);
        } else if (s3.head(Config.JAR_KEY).isEmpty()) {
            throw new IllegalStateException("not running from the jar and no jar on S3: build with 'mvn package' "
                    + "and run 'java -jar target/dsp-ocr.jar ...'");
        }
    }

    static Path ownJar() {
        try {
            Path p = Path.of(LocalApp.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return p.toString().endsWith(".jar") && Files.isRegularFile(p) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }
}
