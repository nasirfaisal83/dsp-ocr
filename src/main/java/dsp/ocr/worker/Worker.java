package dsp.ocr.worker;

import dsp.ocr.common.Args;
import dsp.ocr.common.Aws;
import dsp.ocr.common.Config;
import dsp.ocr.common.Ec2Ops;
import dsp.ocr.common.Json;
import dsp.ocr.common.Messages.ImageResult;
import dsp.ocr.common.Messages.ImageTask;
import dsp.ocr.common.QueueOps;
import dsp.ocr.common.S3Ops;
import net.sourceforge.tess4j.TesseractException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;

import javax.net.ssl.SSLException;
import java.awt.image.BufferedImage;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Worker node. Repeatedly: take one image task from the manager's task queue, download the image,
 * OCR it, save the result on S3, send the text (or a short error description) to the manager, and
 * only then delete the task.
 *
 * <ul>
 *   <li>A task is deleted only after its result was sent, so if this node dies mid-task the message
 *       becomes visible again (visibility timeout) and another worker processes it.</li>
 *   <li>While a task is being processed its visibility is extended (heartbeat) so slow-but-alive
 *       work is not duplicated; after {@link Config#TASK_MAX_PROCESSING}s the heartbeat stops.</li>
 *   <li>Any exception becomes an error result and the worker continues with the next message.</li>
 *   <li>Every minute it checks that its manager's instance still exists; an orphaned worker stops.</li>
 * </ul>
 */
public final class Worker {
    private static final Logger log = LoggerFactory.getLogger(Worker.class);

    private final QueueOps queues;
    private final S3Ops s3;
    private final String managerId;
    private final int threads;
    private final String workerName;
    private final Ec2Ops ec2;
    private final ImageDownloader downloader = new ImageDownloader();
    // 2 threads: a slow manager check never delays the visibility heartbeats of the tasks in progress
    private final ScheduledExecutorService heartbeats = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "heartbeat");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;
    private String tasksUrl;
    private String resultsUrl;

    public Worker(Aws aws, String bucket, String managerId, int threads) {
        this.queues = new QueueOps(aws.sqs);
        this.s3 = new S3Ops(aws.s3, bucket);
        this.ec2 = new Ec2Ops(aws.ec2);
        this.managerId = managerId;
        this.threads = threads;
        this.workerName = hostName();
    }

    public static void main(String[] argv) throws Exception {
        Args a = new Args(argv);
        Region region = a.has("region") ? Region.of(a.get("region", null)) : Config.region();
        int threads = Integer.parseInt(a.get("threads", String.valueOf(Math.max(2, Runtime.getRuntime().availableProcessors()))));
        try (Aws aws = new Aws(region)) {
            new Worker(aws, a.require("bucket"), a.require("manager-id"), threads).run();
        }
        System.exit(0);
    }

    public void run() throws InterruptedException {
        // fail fast if Tesseract is not usable on this node (the bootstrap loop restarts / gives up)
        try (OcrEngine engine = new OcrEngine()) {
            engine.selfTest();
        } catch (Throwable t) {
            log.error("OCR engine self-test failed - cannot work without Tesseract", t);
            System.exit(3);
        }
        tasksUrl = waitForQueue(Config.managerTasksQueue(managerId));
        resultsUrl = waitForQueue(Config.managerResultsQueue(managerId));
        if (tasksUrl == null || resultsUrl == null) {
            log.info("Manager {} queues do not exist (manager finished) - exiting", managerId);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> running = false));
        log.info("Worker {} serving manager {} with {} thread(s)", workerName, managerId, threads);
        if (watchesManager(managerId)) {
            heartbeats.scheduleAtFixedRate(this::checkManager,
                    Config.WORKER_MANAGER_CHECK_EVERY, Config.WORKER_MANAGER_CHECK_EVERY, TimeUnit.SECONDS);
        }

        List<Thread> pool = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(this::loop, "ocr-" + i);
            pool.add(t);
            t.start();
        }
        for (Thread t : pool) t.join();
        log.info("Worker stopped");
    }

    private void loop() {
        try (OcrEngine ocr = new OcrEngine()) { // one Tesseract per thread (not thread safe)
            loop(ocr);
        }
    }

    private void loop(OcrEngine ocr) {
        while (running) {
            try {
                // one message at a time: a busy worker never hoards tasks that idle workers could do
                for (Message m : queues.receive(tasksUrl, 1, Config.LONG_POLL_SECONDS)) {
                    handle(m, ocr);
                }
            } catch (QueueDoesNotExistException e) {
                log.info("Task queue deleted - the manager has finished");
                running = false;
            } catch (SdkException e) {
                log.warn("AWS call failed ({}), retrying", e.getMessage());
                sleep(5_000);
            } catch (Error e) {
                // e.g. native library problems: restart the JVM (the bootstrap loop does it); the task reappears
                log.error("Fatal error, exiting so the node restarts the worker", e);
                System.exit(2);
            } catch (RuntimeException e) {
                log.error("Unexpected error, continuing", e);
            }
        }
    }

    private void handle(Message m, OcrEngine ocr) {
        ImageTask task;
        try {
            task = Json.read(m.body(), ImageTask.class);
        } catch (IllegalArgumentException e) {
            log.warn("Dropping malformed task: {}", m.body());
            queues.delete(tasksUrl, m.receiptHandle());
            return;
        }
        ImageResult result;
        int receives = QueueOps.receiveCount(m);
        if (receives > Config.TASK_MAX_RECEIVES) {
            // previous attempts crashed or stalled the worker(s) handling it: report instead of looping forever
            result = ImageResult.failed(task.jobId(), task.url(),
                    "Gave up after " + (receives - 1) + " attempts (processing this image crashed or stalled the worker)", workerName);
        } else {
            ScheduledFuture<?> heartbeat = startHeartbeat(m.receiptHandle());
            try {
                result = process(task, ocr);
            } finally {
                heartbeat.cancel(false);
            }
        }
        saveResult(result);                               // 1. keep it on S3 (survives a manager crash)
        sendResult(result);                               // 2. notify the manager
        queues.delete(tasksUrl, m.receiptHandle());       // 3. only then remove the task
    }

    /**
     * Best effort copy of the result on S3 (same key for the same image, so retries overwrite it).
     * If the manager dies, the manager that takes over the job loads these instead of redoing the images.
     */
    private void saveResult(ImageResult result) {
        try {
            s3.putString(Config.jobResultKey(result.jobId(), sha1(result.url())), Json.write(result));
        } catch (Exception e) {
            log.warn("Could not save the result of {} on S3 ({}) - still sending it to the manager", result.url(), e.getMessage());
        }
    }

    /** Orphaned worker: if its manager's instance is gone, stop (the node then powers off and terminates). */
    private void checkManager() {
        try {
            Optional<String> state = ec2.state(managerId);
            if (managerGone(state)) {
                log.info("Manager {} is {} - stopping (its clients resubmit their jobs to another manager)",
                        managerId, state.orElse("gone"));
                running = false;
            }
        } catch (Exception e) {
            log.debug("manager check failed: {}", e.getMessage()); // an AWS error never counts as "manager dead"
        }
    }

    /** Same rule as the local application's health check: only pending/running counts as alive. */
    static boolean managerGone(Optional<String> state) {
        return state.isEmpty() || !Ec2Ops.isAlive(state.get());
    }

    /** Only a real EC2 manager is watched (not the "dev" manager of a run on a developer computer). */
    static boolean watchesManager(String managerId) {
        return managerId.startsWith("i-");
    }

    ImageResult process(ImageTask task, OcrEngine ocr) {
        long start = System.nanoTime();
        try {
            ImageDownloader.Download download = downloader.download(task.url());
            BufferedImage image = ImageDownloader.decode(download);
            String text = ocr.recognize(image);
            log.info("OCR {} -> {} chars in {} ms", task.url(), text.length(), (System.nanoTime() - start) / 1_000_000);
            if (text.getBytes(StandardCharsets.UTF_8).length > Config.MAX_INLINE_TEXT_BYTES) {
                // too big for an SQS message: store on S3 and send a reference
                String key = Config.jobTextKey(task.jobId(), sha1(task.url()));
                s3.putString(key, text);
                return ImageResult.storedOnS3(task.jobId(), task.url(), key, workerName);
            }
            return ImageResult.ok(task.jobId(), task.url(), text, workerName);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ImageResult.failed(task.jobId(), task.url(), "Interrupted", workerName);
        } catch (Exception e) {
            String reason = describe(e);
            log.info("FAILED {} -> {}", task.url(), reason);
            return ImageResult.failed(task.jobId(), task.url(), reason, workerName);
        }
    }

    /** A short, human readable description of what went wrong (shown in the output HTML). */
    static String describe(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        String text;
        if (e instanceof ImageDownloader.ImageException) text = msg;
        else if (e instanceof UnknownHostException) text = "Unknown host: " + msg;
        else if (e instanceof HttpConnectTimeoutException) text = "Connection timed out";
        else if (e instanceof HttpTimeoutException) text = "Download timed out";
        else if (e instanceof ConnectException) text = "Connection failed" + (msg.isEmpty() ? "" : ": " + msg);
        else if (e instanceof SSLException) text = "SSL error: " + msg;
        else if (e instanceof TesseractException) text = "OCR failed: " + msg;
        else text = e.getClass().getSimpleName() + (msg.isEmpty() ? "" : ": " + msg);
        text = text.replaceAll("\\s+", " ").strip();
        return text.length() > 200 ? text.substring(0, 197) + "..." : text;
    }

    private ScheduledFuture<?> startHeartbeat(String receiptHandle) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Config.TASK_MAX_PROCESSING);
        return heartbeats.scheduleAtFixedRate(() -> {
            if (System.nanoTime() > deadline) return; // stuck: let the message become visible for another worker
            try {
                queues.changeVisibility(tasksUrl, receiptHandle, Config.TASK_VISIBILITY);
            } catch (Exception e) {
                log.debug("visibility extension failed: {}", e.getMessage());
            }
        }, Config.TASK_HEARTBEAT_EVERY, Config.TASK_HEARTBEAT_EVERY, TimeUnit.SECONDS);
    }

    /** Retries transient failures; if it still fails the task is not deleted and will be retried later. */
    private void sendResult(ImageResult result) {
        for (int attempt = 1; ; attempt++) {
            try {
                queues.send(resultsUrl, result);
                return;
            } catch (SdkException e) {
                if (attempt == 5 || e instanceof QueueDoesNotExistException) throw e;
                sleep(1_000L * attempt);
            }
        }
    }

    private String waitForQueue(String name) {
        for (int i = 0; i < 12; i++) {
            var url = queues.lookup(name);
            if (url.isPresent()) return url.get();
            sleep(5_000);
        }
        return null;
    }

    private static String sha1(String s) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "worker";
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
