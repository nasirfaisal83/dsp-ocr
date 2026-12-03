package dsp.ocr.manager;

import dsp.ocr.common.Args;
import dsp.ocr.common.Aws;
import dsp.ocr.common.Config;
import dsp.ocr.common.Ec2Ops;
import dsp.ocr.common.Json;
import dsp.ocr.common.Messages;
import dsp.ocr.common.Messages.ImageResult;
import dsp.ocr.common.Messages.ImageTask;
import dsp.ocr.common.Messages.ManagerReply;
import dsp.ocr.common.Messages.ManagerRequest;
import dsp.ocr.common.QueueOps;
import dsp.ocr.common.S3Ops;
import dsp.ocr.common.Summary;
import dsp.ocr.common.UserData.NodeSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.imds.Ec2MetadataClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manager node. Serves many local applications at the same time:
 * <ul>
 *   <li>inbox thread - reads new-task / terminate messages and hands each new task to the setup pool;</li>
 *   <li>setup pool - downloads a job's input file, loads results already saved on S3 (resumed job)
 *       and enqueues one task per distinct image URL that is not done yet;</li>
 *   <li>result pollers - collect the workers' results for all jobs concurrently;</li>
 *   <li>completion pool - builds a job's summary file, uploads it and notifies that client;</li>
 *   <li>scheduler - scales workers and keeps in-progress new-task messages invisible (heartbeat).</li>
 * </ul>
 * The manager never downloads images, runs OCR or renders HTML - that is the workers' and the
 * local application's job.
 */
public final class Manager {
    private static final Logger log = LoggerFactory.getLogger(Manager.class);
    private static final int RESULT_POLLERS = 3;

    private final QueueOps queues;
    private final S3Ops s3;
    private final Ec2Ops ec2;
    private final String managerId;
    private final boolean localMode;
    private final WorkerScaler scaler;

    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService setupPool = Executors.newFixedThreadPool(4, named("setup", false));
    private final ExecutorService completionPool = Executors.newFixedThreadPool(2, named("complete", false));
    /** Loads results saved on S3 in parallel (only used when a job is resumed). */
    private final ExecutorService loadPool = Executors.newFixedThreadPool(8, named("load", true));
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, named("sched", true));
    private volatile boolean terminating;
    private volatile boolean running = true;
    private String inboxUrl;
    private String tasksUrl;
    private String resultsUrl;

    Manager(Aws aws, NodeSettings settings, String managerId, boolean localMode) {
        this.queues = new QueueOps(aws.sqs);
        this.s3 = new S3Ops(aws.s3, settings.bucket());
        this.ec2 = new Ec2Ops(aws.ec2);
        this.managerId = managerId;
        this.localMode = localMode;
        this.scaler = new WorkerScaler(ec2, settings, managerId, jobs::values);
    }

    /**
     * On EC2: {@code Manager --region R --bucket B --ami AMI --prebaked true ...} (built by the local app).
     * On a developer computer: {@code Manager --bucket B --local-id dev} (no EC2 workers are started).
     */
    public static void main(String[] argv) {
        Args a = new Args(argv);
        String localId = a.get("local-id", null);
        Region region = a.has("region") ? Region.of(a.get("region", null)) : Config.region();
        NodeSettings settings = localId != null
                ? new NodeSettings(region, a.require("bucket"), new Ec2Ops.AmiChoice("none", true, "local"),
                        "t2.micro", "none", null, Config.HARD_INSTANCE_LIMIT)
                : NodeSettings.fromArgs(a);
        String id = localId != null ? localId : ownInstanceId();
        try (Aws aws = new Aws(region)) {
            new Manager(aws, settings, id, localId != null).run();
        } catch (Exception e) {
            log.error("Manager crashed", e);
            System.exit(1); // the bootstrap script restarts it; in-progress jobs are redelivered by SQS
        }
        System.exit(0);
    }

    void run() {
        inboxUrl = queues.getOrCreate(Config.managerInboxQueue(managerId), Config.INBOX_VISIBILITY);
        tasksUrl = queues.getOrCreate(Config.managerTasksQueue(managerId), Config.TASK_VISIBILITY);
        resultsUrl = queues.getOrCreate(Config.managerResultsQueue(managerId), Config.RESULTS_VISIBILITY);
        if (!localMode && ec2.tag(managerId, Config.TAG_STATUS).filter(Config.STATUS_TERMINATING::equals).isPresent()) {
            log.info("Restarted while terminating - resuming termination");
            terminating = true;
        }
        log.info("Manager {} ready (inbox {})", managerId, inboxUrl);

        for (int i = 0; i < RESULT_POLLERS; i++) {
            Thread t = new Thread(this::pollResults, "results-" + i);
            t.setDaemon(true);
            t.start();
        }
        scheduler.scheduleWithFixedDelay(this::reconcileWorkers, 0, Config.SCALER_PERIOD, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::extendInboxVisibility,
                Config.INBOX_HEARTBEAT_EVERY, Config.INBOX_HEARTBEAT_EVERY, TimeUnit.SECONDS);

        pollInbox();
        shutdown();
    }

    // ---------------------------------------------------------------------------- inbox

    private void pollInbox() {
        while (!(terminating && jobs.isEmpty())) {
            try {
                int wait = terminating ? 5 : Config.LONG_POLL_SECONDS;
                for (Message m : queues.receive(inboxUrl, 10, wait)) handleRequest(m);
            } catch (SdkException e) {
                log.warn("Inbox poll failed ({}), retrying", e.getMessage());
                sleep(3_000);
            } catch (RuntimeException e) {
                log.error("Unexpected error in inbox loop", e);
            }
        }
    }

    private void handleRequest(Message m) {
        ManagerRequest r;
        try {
            r = Json.read(m.body(), ManagerRequest.class);
        } catch (IllegalArgumentException e) {
            log.warn("Dropping malformed request: {}", m.body());
            queues.delete(inboxUrl, m.receiptHandle());
            return;
        }
        if (Messages.TERMINATE.equals(r.type())) {
            if (!terminating) {
                log.info("Terminate requested: no new jobs accepted, finishing {} active job(s)", jobs.size());
                terminating = true;
                if (!localMode) tagStatus(Config.STATUS_TERMINATING);
            }
            queues.delete(inboxUrl, m.receiptHandle());
        } else if (Messages.NEW_TASK.equals(r.type())) {
            if (terminating) {
                log.info("Rejecting job {}: manager is terminating", r.jobId());
                reply(r.replyQueueUrl(), ManagerReply.rejected(r.jobId(), "manager is terminating"));
                deleteQuietly(Config.clientMarkerKey(managerId, r.jobId()));
                queues.delete(inboxUrl, m.receiptHandle());
                return;
            }
            Job existing = jobs.get(r.jobId());
            if (existing != null) { // redelivered while still being worked on
                existing.inboxReceipt(m.receiptHandle());
                return;
            }
            int n = r.filesPerWorker() == null ? 1 : r.filesPerWorker();
            Job job = new Job(r.jobId(), r.inputKey(), r.replyQueueUrl(), n, m.receiptHandle());
            if (jobs.putIfAbsent(job.jobId(), job) == null) {
                setupPool.submit(() -> setup(job));
            }
            // NOTE: the message is NOT deleted here - it stays in flight until the job is done
        } else {
            log.warn("Dropping unknown request type {}", r.type());
            queues.delete(inboxUrl, m.receiptHandle());
        }
    }

    private void setup(Job job) {
        try {
            List<String> lines = Job.parseInput(s3.getString(job.inputKey()));
            job.initialize(lines);
            int saved = loadSavedResults(job);
            List<ImageTask> tasks = new ArrayList<>();
            for (String url : job.pendingUrls()) tasks.add(new ImageTask(job.jobId(), url));
            queues.sendBatch(tasksUrl, tasks);
            job.markDispatched();
            if (saved == 0) {
                log.info("Job {}: {} lines, {} distinct images queued (n={})",
                        job.jobId(), lines.size(), tasks.size(), job.filesPerWorker());
            } else {
                log.info("Job {}: {} lines, {} distinct images, {} already done (saved on S3), {} queued (n={})",
                        job.jobId(), lines.size(), job.uniqueUrls().size(), saved, tasks.size(), job.filesPerWorker());
            }
            scheduler.execute(this::reconcileWorkers);
            maybeComplete(job); // empty input, or every result already arrived
        } catch (NoSuchKeyException e) {
            fail(job, "input file not found on S3: " + job.inputKey());
        } catch (Exception e) {
            // transient problem: forget the job; its new-task message becomes visible again and is retried
            log.error("Setting up job {} failed, it will be retried", job.jobId(), e);
            jobs.remove(job.jobId());
        }
    }

    /**
     * Workers save every result on S3 as well as sending it. If this job was already worked on by a
     * manager that died (the client resubmitted it) or by this manager before a restart, the images
     * done back then are loaded here and not sent to the workers again.
     */
    private int loadSavedResults(Job job) throws InterruptedException {
        List<String> keys = s3.keys(Config.jobResultsPrefix(job.jobId()));
        if (keys.isEmpty()) return 0;
        List<Future<ImageResult>> loads = new ArrayList<>(keys.size());
        for (String key : keys) loads.add(loadPool.submit(() -> Json.read(s3.getString(key), ImageResult.class)));
        int loaded = 0;
        for (Future<ImageResult> load : loads) {
            try {
                if (job.record(load.get())) loaded++;
            } catch (ExecutionException e) { // unreadable: that image is simply processed again
                log.debug("could not load a saved result of {}: {}", job.jobId(), e.getCause().getMessage());
            }
        }
        return loaded;
    }

    // ---------------------------------------------------------------------------- results

    private void pollResults() {
        while (running) {
            try {
                List<Message> messages = queues.receive(resultsUrl, 10, Config.LONG_POLL_SECONDS);
                List<Message> handled = new ArrayList<>();
                for (Message m : messages) {
                    ImageResult r;
                    try {
                        r = Json.read(m.body(), ImageResult.class);
                    } catch (IllegalArgumentException e) {
                        handled.add(m);
                        continue;
                    }
                    Job job = jobs.get(r.jobId());
                    if (job == null) {            // late duplicate of a finished job
                        handled.add(m);
                        continue;
                    }
                    if (!job.isInitialized()) {   // its setup is still running: let SQS redeliver it
                        continue;
                    }
                    job.record(r);
                    handled.add(m);
                    maybeComplete(job);
                }
                queues.deleteBatch(resultsUrl, handled);
            } catch (QueueDoesNotExistException e) {
                return;
            } catch (Exception e) {
                if (!running) return;
                log.warn("Result poll failed ({}), retrying", e.getMessage());
                sleep(2_000);
            }
        }
    }

    private void maybeComplete(Job job) {
        if (job.isComplete() && job.startCompleting()) {
            completionPool.submit(() -> complete(job));
        }
    }

    /** Builds the summary file, uploads it to S3 and tells the client where it is. */
    private void complete(Job job) {
        try {
            Summary summary = job.toSummary(s3::getString);
            String key = Config.jobSummaryKey(job.jobId());
            s3.putString(key, Json.write(summary));
            reply(job.replyQueueUrl(), ManagerReply.done(job.jobId(), key));
            finish(job);
            log.info("Job {} done: {} entries in {} ms", job.jobId(), summary.entries().size(), job.ageMillis());
        } catch (Exception e) {
            log.error("Completing job {} failed, retrying in 10s", job.jobId(), e);
            job.completionFailed();
            scheduler.schedule(() -> maybeComplete(job), 10, TimeUnit.SECONDS);
        }
    }

    private void fail(Job job, String reason) {
        log.warn("Job {} failed: {}", job.jobId(), reason);
        reply(job.replyQueueUrl(), ManagerReply.failed(job.jobId(), reason));
        finish(job);
    }

    private void finish(Job job) {
        deleteQuietly(Config.clientMarkerKey(managerId, job.jobId()));
        try {
            queues.delete(inboxUrl, job.inboxReceipt());
        } catch (Exception e) {
            log.debug("could not delete new-task message of {}: {}", job.jobId(), e.getMessage());
        }
        jobs.remove(job.jobId());
    }

    private void reply(String replyQueueUrl, ManagerReply reply) {
        try {
            queues.send(replyQueueUrl, reply);
        } catch (QueueDoesNotExistException e) {
            log.warn("Client of job {} is gone (reply queue deleted)", reply.jobId());
        }
    }

    // ---------------------------------------------------------------------------- periodic

    private void reconcileWorkers() {
        if (localMode || !running) return;
        try {
            scaler.reconcile();
        } catch (Exception e) {
            if (running) log.warn("Worker scaling failed: {}", e.getMessage()); // (interrupted at shutdown: ignore)
        }
    }

    /** Keeps the new-task message of every active job invisible, so only a crash makes it reappear. */
    private void extendInboxVisibility() {
        for (Job job : jobs.values()) {
            try {
                queues.changeVisibility(inboxUrl, job.inboxReceipt(), Config.INBOX_VISIBILITY);
            } catch (Exception e) {
                log.debug("visibility extension for {} failed: {}", job.jobId(), e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------------------- termination

    private void shutdown() {
        log.info("All jobs finished - shutting down");
        running = false;
        scheduler.shutdownNow();
        if (!localMode) {
            try {
                scaler.terminateAll();
            } catch (Exception e) {
                log.error("Could not terminate workers", e);
            }
        }
        try {
            s3.deletePrefix(Config.managerClientsPrefix(managerId));
        } catch (Exception e) {
            log.warn("Could not delete client markers: {}", e.getMessage());
        }
        queues.deleteQueue(tasksUrl);
        queues.deleteQueue(resultsUrl);
        queues.deleteQueue(inboxUrl);
        setupPool.shutdownNow();
        loadPool.shutdownNow();
        completionPool.shutdown();
        try {
            completionPool.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!localMode) {
            log.info("Terminating manager instance {}", managerId);
            uploadOwnLog();
            ec2.terminate(List.of(managerId));
        }
    }

    /** Keeps the manager's log after its instance is gone (s3://bucket/ocr/logs/manager-<id>.log). */
    private void uploadOwnLog() {
        Path logFile = Path.of(Config.NODE_LOG_FILE);
        if (!Files.isReadable(logFile)) return;
        try {
            s3.putFile(Config.managerLogKey(managerId), logFile);
        } catch (Exception e) {
            log.warn("Could not upload the manager log: {}", e.getMessage());
        }
    }

    private void tagStatus(String status) {
        try {
            ec2.setTag(managerId, Config.TAG_STATUS, status);
        } catch (Exception e) {
            log.warn("Could not tag manager status: {}", e.getMessage());
        }
    }

    private void deleteQuietly(String key) {
        try {
            s3.delete(key);
        } catch (Exception e) {
            log.debug("could not delete {}: {}", key, e.getMessage());
        }
    }

    private static String ownInstanceId() {
        try (Ec2MetadataClient imds = Ec2MetadataClient.create()) {
            return imds.get("/latest/meta-data/instance-id").asString().strip();
        }
    }

    private static ThreadFactory named(String prefix, boolean daemon) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + n.getAndIncrement());
            t.setDaemon(daemon);
            return t;
        };
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
