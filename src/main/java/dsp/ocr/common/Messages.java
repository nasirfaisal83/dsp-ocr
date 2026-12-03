package dsp.ocr.common;

/**
 * The four message kinds of the assignment (all JSON over SQS).
 *
 * <pre>
 *  LocalApp --ManagerRequest(NEW_TASK | TERMINATE)--> manager inbox queue
 *  Manager  --ImageTask-----------------------------> manager tasks queue   (shared by all its workers)
 *  Worker   --ImageResult---------------------------> manager results queue
 *  Manager  --ManagerReply(DONE | REJECTED | FAILED)-> the client's private reply queue
 * </pre>
 */
public final class Messages {
    private Messages() {}

    public static final String NEW_TASK = "NEW_TASK";
    public static final String TERMINATE = "TERMINATE";
    public static final String DONE = "DONE";
    public static final String REJECTED = "REJECTED";
    public static final String FAILED = "FAILED";

    /** "new task" (location of the input file on S3) or "terminate", from a local application. */
    public record ManagerRequest(String type, String jobId, String inputKey, String replyQueueUrl, Integer filesPerWorker) {
        public static ManagerRequest newTask(String jobId, String inputKey, String replyQueueUrl, int filesPerWorker) {
            return new ManagerRequest(NEW_TASK, jobId, inputKey, replyQueueUrl, filesPerWorker);
        }

        public static ManagerRequest terminate() {
            return new ManagerRequest(TERMINATE, null, null, null, null);
        }
    }

    /** "new image task": one image URL of one job. */
    public record ImageTask(String jobId, String url) {}

    /**
     * "done OCR": the text found in the image, or a short description of what went wrong.
     * Exactly one of {@code text}, {@code textKey} (text too big for SQS, stored on S3) or {@code error} is set
     * ({@code text} may be the empty string when the image contains no text).
     */
    public record ImageResult(String jobId, String url, String text, String textKey, String error, String worker) {
        public static ImageResult ok(String jobId, String url, String text, String worker) {
            return new ImageResult(jobId, url, text, null, null, worker);
        }

        public static ImageResult storedOnS3(String jobId, String url, String textKey, String worker) {
            return new ImageResult(jobId, url, null, textKey, null, worker);
        }

        public static ImageResult failed(String jobId, String url, String error, String worker) {
            return new ImageResult(jobId, url, null, null, error, worker);
        }
    }

    /** "done" (S3 location of the summary file), or why the manager did not process the job. */
    public record ManagerReply(String type, String jobId, String summaryKey, String reason) {
        public static ManagerReply done(String jobId, String summaryKey) {
            return new ManagerReply(DONE, jobId, summaryKey, null);
        }

        public static ManagerReply rejected(String jobId, String reason) {
            return new ManagerReply(REJECTED, jobId, null, reason);
        }

        public static ManagerReply failed(String jobId, String reason) {
            return new ManagerReply(FAILED, jobId, null, reason);
        }
    }
}
