package dsp.ocr.common;

import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sts.StsClient;

import java.time.Duration;

/**
 * Holds one client per AWS service. All clients are thread safe and share one HTTP connection pool.
 *
 * <p>Credentials come from the SDK default provider chain: on the local computer that is
 * ~/.aws/credentials, on EC2 it is the instance profile (temporary role credentials served by IMDSv2).
 * No credentials are ever written into code, jars, user-data or messages.
 */
public final class Aws implements AutoCloseable {
    public final Region region;
    public final S3Client s3;
    public final SqsClient sqs;
    public final Ec2Client ec2;
    private final SdkHttpClient http;
    private final DefaultCredentialsProvider credentials;

    public Aws(Region region) {
        this.region = region;
        // socket timeout must be longer than the 20s SQS long poll
        this.http = ApacheHttpClient.builder()
                .maxConnections(64)
                .connectionTimeout(Duration.ofSeconds(10))
                .socketTimeout(Duration.ofSeconds(45))
                .build();
        this.credentials = DefaultCredentialsProvider.builder().build();
        this.s3 = S3Client.builder().region(region).httpClient(http).credentialsProvider(credentials).build();
        this.sqs = SqsClient.builder().region(region).httpClient(http).credentialsProvider(credentials).build();
        this.ec2 = Ec2Client.builder().region(region).httpClient(http).credentialsProvider(credentials).build();
    }

    public String accountId() {
        try (StsClient sts = StsClient.builder().region(region).httpClient(http).credentialsProvider(credentials).build()) {
            return sts.getCallerIdentity().account();
        }
    }

    @Override
    public void close() {
        s3.close();
        sqs.close();
        ec2.close();
        http.close();
        credentials.close();
    }
}
