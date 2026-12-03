package dsp.ocr;

import dsp.ocr.common.Aws;
import dsp.ocr.common.Config;
import dsp.ocr.common.Ec2Ops;
import dsp.ocr.common.Json;
import dsp.ocr.common.Messages;
import dsp.ocr.common.Messages.ManagerReply;
import dsp.ocr.common.Messages.ManagerRequest;
import dsp.ocr.common.QueueOps;
import dsp.ocr.common.S3Ops;
import dsp.ocr.common.Summary;
import dsp.ocr.common.UserData.NodeSettings;
import dsp.ocr.local.HtmlWriter;
import dsp.ocr.local.LocalSupport;
import dsp.ocr.local.ManagerLocator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The local application:
 * <pre>java -jar dsp-ocr.jar inputFileName outputFileName manager-clients-n worker-files-n [terminate]</pre>
 * Uploads the input file to S3, finds an available manager (or starts one), sends it a new-task
 * message, waits on its own reply queue for the "done" message, downloads the summary file and
 * writes the HTML output. With {@code terminate} it then tells the manager to shut down.
 */
public final class LocalApp {
    private static final Logger log = LoggerFactory.getLogger(LocalApp.class);
    private static final String USAGE =
            "usage: java -jar dsp-ocr.jar inputFileName outputFileName manager-clients-n worker-files-n [terminate]";

    /** RETRY: the manager refused (it is terminating). DEAD: the manager's instance is gone. */
    private enum Kind { DONE, RETRY, DEAD, FAILED }

    private record Outcome(Kind kind, String value) {}

    private final Aws aws;
    private final Path input;
    private final Path output;
    private final int managerClientsN;
    private final int workerFilesN;
    private final boolean terminate;
    private final QueueOps queues;
    private final Ec2Ops ec2;
    private volatile boolean finished;
    private volatile String replyUrl;
    private volatile String marker;
    private S3Ops s3;

    LocalApp(Aws aws, Path input, Path output, int managerClientsN, int workerFilesN, boolean terminate) {
        this.aws = aws;
        this.input = input;
        this.output = output;
        this.managerClientsN = managerClientsN;
        this.workerFilesN = workerFilesN;
        this.terminate = terminate;
        this.queues = new QueueOps(aws.sqs);
        this.ec2 = new Ec2Ops(aws.ec2);
    }

    public static void main(String[] args) {
        if (args.length < 4 || args.length > 5 || (args.length == 5 && !args[4].equalsIgnoreCase("terminate"))) {
            System.err.println(USAGE);
            System.exit(2);
        }
        int managerClientsN;
        int workerFilesN;
        try {
            managerClientsN = Integer.parseInt(args[2]);
            workerFilesN = Integer.parseInt(args[3]);
        } catch (NumberFormatException e) {
            System.err.println("manager-clients-n and worker-files-n must be integers\n" + USAGE);
            System.exit(2);
            return;
        }
        if (managerClientsN < 1 || workerFilesN < 1) {
            System.err.println("manager-clients-n and worker-files-n must be at least 1\n" + USAGE);
            System.exit(2);
        }
        Path input = Path.of(args[0]);
        if (!Files.isRegularFile(input)) {
            System.err.println("input file not found: " + input);
            System.exit(2);
        }
        int code;
        try (Aws aws = new Aws(Config.region())) {
            code = new LocalApp(aws, input, Path.of(args[1]), managerClientsN, workerFilesN, args.length == 5).run();
        } catch (Exception e) {
            log.error("Failed: {}", e.getMessage(), e);
            code = 1;
        }
        System.exit(code);
    }

    int run() throws IOException {
        long start = System.nanoTime();
        s3 = new S3Ops(aws.s3, Config.bucket(aws.accountId()));
        s3.ensureBucket(aws.region);
        String devManager = Config.devManagerId();
        if (devManager == null) LocalSupport.publishJar(s3);

        // 1. upload the input file
        String jobId = UUID.randomUUID().toString();
        String inputKey = Config.jobInputKey(jobId);
        s3.putFile(inputKey, input);
        // our private reply queue: only this client reads it
        replyUrl = queues.getOrCreate(Config.clientReplyQueue(jobId), Config.REPLY_VISIBILITY);
        Runtime.getRuntime().addShutdownHook(new Thread(this::cleanupIfInterrupted));
        log.info("Job {}: input uploaded to s3://{}/{}", jobId, s3.bucket(), inputKey);

        ManagerLocator locator = devManager == null ? new ManagerLocator(ec2, queues, s3, new NodeSettings(
                aws.region, s3.bucket(), ec2.resolveAmi(), Config.instanceType(), Config.instanceProfile(),
                Config.keyName(), Config.maxInstances())) : null;

        // 2-4. pick / start a manager, send the new-task message, wait; fail over if that manager dies
        Set<String> tried = new HashSet<>();
        String summaryKey = null;
        String managerId = null;
        for (int attempt = 1; attempt <= Config.CLIENT_MAX_ATTEMPTS && summaryKey == null; attempt++) {
            ManagerLocator.Choice choice = devManager != null
                    ? new ManagerLocator.Choice(devManager, queues.getOrCreate(Config.managerInboxQueue(devManager), Config.INBOX_VISIBILITY), false)
                    : locator.acquire(managerClientsN, tried);
            managerId = choice.managerId();
            marker = Config.clientMarkerKey(managerId, jobId);
            s3.putString(marker, "");
            try {
                queues.send(choice.inboxUrl(), ManagerRequest.newTask(jobId, inputKey, replyUrl, workerFilesN));
            } catch (QueueDoesNotExistException e) {
                log.warn("Manager {} disappeared before we could submit, trying another one", managerId);
                tried.add(managerId);
                deleteMarker();
                continue;
            }
            log.info("Job submitted to manager {}{} (worker-files-n={}) - waiting for the result",
                    managerId, choice.launched() ? " (just started, booting)" : "", workerFilesN);
            Outcome outcome = waitForReply(jobId, managerId, devManager != null);
            switch (outcome.kind()) {
                case DONE -> summaryKey = outcome.value();
                case FAILED -> throw new IllegalStateException("the manager could not process the job: " + outcome.value());
                case RETRY -> {
                    log.warn("{} - trying another manager", outcome.value());
                    tried.add(managerId);
                    deleteMarker();
                }
                case DEAD -> {
                    // the job is resubmitted with the same id: images the workers already saved on S3
                    // are loaded by the next manager instead of being processed again
                    log.warn("{} - resubmitting the job to another manager (finished images are kept)", outcome.value());
                    tried.add(managerId);
                    deleteMarker();
                    deleteQueuesOf(managerId);
                }
            }
        }
        if (summaryKey == null) {
            throw new IllegalStateException("no manager completed the job after " + Config.CLIENT_MAX_ATTEMPTS + " attempts");
        }

        // 5. download the summary and write the HTML
        Summary summary = Json.read(s3.getString(summaryKey), Summary.class);
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(output, HtmlWriter.render(summary), StandardCharsets.UTF_8);
        long failed = summary.entries().stream().filter(Summary.Entry::failed).count();

        // 6. clean up everything this client created
        finished = true;
        queues.deleteQueue(replyUrl);
        s3.deletePrefix(Config.jobPrefix(jobId));

        double seconds = (System.nanoTime() - start) / 1e9;
        log.info("Done: {} written ({} entries: {} with text, {} failed) in {} s",
                output.toAbsolutePath(), summary.entries().size(), summary.entries().size() - failed, failed,
                String.format("%.1f", seconds));

        // 7. optional termination of the manager
        if (terminate) {
            Optional<String> inbox = queues.lookup(Config.managerInboxQueue(managerId));
            if (inbox.isPresent()) {
                queues.send(inbox.get(), ManagerRequest.terminate());
                log.info("Terminate message sent to manager {}: it finishes the jobs it still has, terminates its workers and itself", managerId);
            } else {
                log.info("Manager {} is already shutting down", managerId);
            }
        }
        return 0;
    }

    private Outcome waitForReply(String jobId, String managerId, boolean devMode) {
        long started = System.nanoTime();
        long nextHealthCheck = System.nanoTime() + seconds(Config.CLIENT_HEALTH_CHECK_EVERY);
        long nextProgress = System.nanoTime() + seconds(60);
        while (true) {
            for (Message m : queues.receive(replyUrl, 10, Config.LONG_POLL_SECONDS)) {
                queues.delete(replyUrl, m.receiptHandle());
                ManagerReply reply;
                try {
                    reply = Json.read(m.body(), ManagerReply.class);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (!jobId.equals(reply.jobId())) continue;
                switch (reply.type()) {
                    case Messages.DONE -> { return new Outcome(Kind.DONE, reply.summaryKey()); }
                    case Messages.REJECTED -> { return new Outcome(Kind.RETRY, "manager " + managerId + " rejected the job (" + reply.reason() + ")"); }
                    case Messages.FAILED -> { return new Outcome(Kind.FAILED, reply.reason()); }
                    default -> { }
                }
            }
            long now = System.nanoTime();
            if (!devMode && now >= nextHealthCheck) {
                Optional<String> state = ec2.state(managerId);
                if (state.isEmpty() || !Ec2Ops.isAlive(state.get())) {
                    return new Outcome(Kind.DEAD, "manager " + managerId + " is " + state.orElse("gone"));
                }
                nextHealthCheck = now + seconds(Config.CLIENT_HEALTH_CHECK_EVERY);
            }
            if (now >= nextProgress) {
                log.info("Still waiting for manager {} ({} s)", managerId, (now - started) / 1_000_000_000L);
                nextProgress = now + seconds(60);
            }
        }
    }

    /**
     * A dead manager cannot delete its own queues. Deleting them frees them and makes its orphaned
     * workers stop at their next receive (they also notice by themselves within a minute).
     */
    private void deleteQueuesOf(String deadManagerId) {
        for (String name : List.of(Config.managerInboxQueue(deadManagerId), Config.managerTasksQueue(deadManagerId),
                Config.managerResultsQueue(deadManagerId))) {
            try {
                queues.lookup(name).ifPresent(queues::deleteQueue);
            } catch (Exception e) {
                log.debug("could not delete queue {}: {}", name, e.getMessage());
            }
        }
        log.info("Deleted the queues of dead manager {}", deadManagerId);
    }

    /** Ctrl-C before the result arrived: remove our reply queue and our "client" marker. */
    private void cleanupIfInterrupted() {
        if (finished) return;
        try {
            if (replyUrl != null) queues.deleteQueue(replyUrl);
            deleteMarker();
        } catch (Exception ignored) {
            // best effort while the JVM exits
        }
    }

    private void deleteMarker() {
        if (marker != null && s3 != null) {
            try {
                s3.delete(marker);
            } catch (Exception e) {
                log.debug("could not delete marker: {}", e.getMessage());
            }
        }
    }

    private static long seconds(int s) {
        return s * 1_000_000_000L;
    }
}
