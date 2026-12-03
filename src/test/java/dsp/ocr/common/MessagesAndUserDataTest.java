package dsp.ocr.common;

import dsp.ocr.common.Messages.ImageResult;
import dsp.ocr.common.Messages.ManagerReply;
import dsp.ocr.common.Messages.ManagerRequest;
import dsp.ocr.common.UserData.NodeSettings;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessagesAndUserDataTest {

    @Test
    void savedResultsLiveInTheJobFolderSoTheyAreCleanedUpWithIt() {
        assertTrue(Config.jobResultKey("job1", "abc").startsWith(Config.jobPrefix("job1")));
        assertTrue(Config.jobResultKey("job1", "abc").startsWith(Config.jobResultsPrefix("job1")));
        assertEquals("ocr/jobs/job1/results/abc.json", Config.jobResultKey("job1", "abc"));
    }

    @Test
    void messagesRoundTripThroughJson() {
        ManagerRequest req = ManagerRequest.newTask("job", "ocr/jobs/job/input.txt", "https://sqs/q", 5);
        assertEquals(req, Json.read(Json.write(req), ManagerRequest.class));

        ImageResult res = ImageResult.failed("job", "http://x/y.png", "HTTP 404 Not Found", "w1");
        assertEquals(res, Json.read(Json.write(res), ImageResult.class));
        assertFalse(Json.write(res).contains("\"text\""), "null fields are not sent");

        ManagerReply done = Json.read("{\"type\":\"DONE\",\"jobId\":\"j\",\"summaryKey\":\"k\",\"futureField\":1}", ManagerReply.class);
        assertEquals(Messages.DONE, done.type());
        assertNull(done.reason());
    }

    @Test
    void malformedMessagesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> Json.read("not json", ManagerRequest.class));
    }

    private static NodeSettings settings(boolean prebaked) {
        return new NodeSettings(Region.US_EAST_1, "dsp-ocr-123", new Ec2Ops.AmiChoice("ami-1", prebaked, "t"),
                "t2.micro", "LabInstanceProfile", null, 19);
    }

    @Test
    void prebakedUserDataOnlyDownloadsTheJarAndRuns() {
        String script = UserData.forWorker(settings(true), "i-0abc", 2);
        assertTrue(script.startsWith("#!/bin/bash"));
        assertTrue(script.contains("aws s3 cp \"s3://dsp-ocr-123/ocr/code/dsp-ocr.jar\""));
        assertTrue(script.contains("dsp.ocr.worker.Worker --region us-east-1 --bucket dsp-ocr-123 --manager-id i-0abc --threads 2"));
        assertFalse(script.contains("apt-get"));
        assertFalse(script.contains("{{"), "all placeholders replaced");
        String lower = script.toLowerCase();
        assertFalse(lower.contains("secret") || lower.contains("aws_access_key"), "no credentials in user-data");
        String decoded = new String(Base64.getDecoder().decode(UserData.base64(script)), StandardCharsets.UTF_8);
        assertEquals(script, decoded);
    }

    @Test
    void stockAmiUserDataInstallsDependencies() {
        String script = UserData.forManager(settings(false));
        assertTrue(script.contains("tesseract-ocr"));
        assertTrue(script.contains("dsp.ocr.manager.Manager --region us-east-1 --bucket dsp-ocr-123 --ami ami-1 --prebaked false"));
        assertTrue(script.length() < 16 * 1024, "EC2 user-data limit is 16 KB");
    }

    @Test
    void refusesShellInjectionInArguments() {
        assertThrows(IllegalArgumentException.class, () -> UserData.forWorker(settings(true), "i-1; rm -rf /", 2));
    }
}
