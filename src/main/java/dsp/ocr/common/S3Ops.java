package dsp.ocr.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketConfiguration;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The S3 operations the system needs. The bucket is private; everything is accessed with the SDK. */
public final class S3Ops {
    private static final Logger log = LoggerFactory.getLogger(S3Ops.class);

    private final S3Client s3;
    private final String bucket;

    public S3Ops(S3Client s3, String bucket) {
        this.s3 = s3;
        this.bucket = bucket;
    }

    public String bucket() { return bucket; }

    /** Creates the (private) bucket on first use. */
    public void ensureBucket(Region region) {
        try {
            s3.headBucket(r -> r.bucket(bucket));
            return;
        } catch (S3Exception e) {
            if (e.statusCode() == 403) {
                throw new IllegalStateException("bucket " + bucket + " exists but belongs to another account; set OCR_BUCKET");
            }
            if (e.statusCode() != 404) throw e;
        }
        log.info("Creating private bucket {}", bucket);
        if (Region.US_EAST_1.equals(region)) {
            s3.createBucket(r -> r.bucket(bucket));
        } else {
            s3.createBucket(r -> r.bucket(bucket).createBucketConfiguration(
                    CreateBucketConfiguration.builder().locationConstraint(region.id()).build()));
        }
        try {
            s3.putPublicAccessBlock(r -> r.bucket(bucket).publicAccessBlockConfiguration(c -> c
                    .blockPublicAcls(true).ignorePublicAcls(true).blockPublicPolicy(true).restrictPublicBuckets(true)));
        } catch (S3Exception e) {
            log.debug("could not set public access block (new buckets block public access by default): {}", e.getMessage());
        }
    }

    public void putString(String key, String content) {
        s3.putObject(r -> r.bucket(bucket).key(key).contentType("text/plain; charset=utf-8"),
                RequestBody.fromString(content, StandardCharsets.UTF_8));
    }

    public void putFile(String key, Path file) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromFile(file));
    }

    public String getString(String key) {
        return s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asUtf8String();
    }

    public Optional<HeadObjectResponse> head(String key) {
        try {
            return Optional.of(s3.headObject(r -> r.bucket(bucket).key(key)));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) return Optional.empty();
            throw e;
        }
    }

    public void delete(String key) {
        s3.deleteObject(r -> r.bucket(bucket).key(key));
    }

    /** Number of objects under a prefix (stops counting at {@code atMost}). */
    public int count(String prefix, int atMost) {
        return s3.listObjectsV2(r -> r.bucket(bucket).prefix(prefix).maxKeys(Math.max(1, Math.min(atMost, 1000)))).keyCount();
    }

    /** Keys of every object under a prefix ("folder"). */
    public List<String> keys(String prefix) {
        List<String> keys = new ArrayList<>();
        for (var page : s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix))) {
            page.contents().forEach(o -> keys.add(o.key()));
        }
        return keys;
    }

    /** Deletes every object under a prefix ("folder"). */
    public void deletePrefix(String prefix) {
        for (var page : s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix))) {
            List<ObjectIdentifier> ids = page.contents().stream()
                    .map(S3Object::key).map(k -> ObjectIdentifier.builder().key(k).build()).toList();
            if (!ids.isEmpty()) {
                s3.deleteObjects(r -> r.bucket(bucket).delete(Delete.builder().objects(ids).quiet(true).build()));
            }
        }
    }

    /** Uploads the application jar only when S3 does not already hold this exact build. */
    public boolean uploadIfChanged(String key, Path file) throws IOException {
        String sha = sha256(file);
        Optional<HeadObjectResponse> existing = head(key);
        if (existing.isPresent() && sha.equals(existing.get().metadata().get("sha256"))) {
            return false;
        }
        s3.putObject(r -> r.bucket(bucket).key(key).metadata(Map.of("sha256", sha)), RequestBody.fromFile(file));
        return true;
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
