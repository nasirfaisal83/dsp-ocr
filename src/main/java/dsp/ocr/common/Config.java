package dsp.ocr.common;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;

/**
 * All names, limits and timings of the system in one place.
 * Anything that may differ between environments can be overridden with an environment variable.
 */
public final class Config {
    private Config() {}

    // ---- identity ---------------------------------------------------------------------------
    /** Prefix of every AWS resource we create (queues, tags, bucket, AMI). */
    public static final String APP = "dsp-ocr";

    // ---- EC2 tags ---------------------------------------------------------------------------
    public static final String TAG_APP = "App";
    public static final String TAG_ROLE = "Role";
    public static final String TAG_NAME = "Name";
    public static final String TAG_MANAGER_ID = "ManagerId";
    public static final String TAG_STATUS = "Status";
    public static final String ROLE_MANAGER = "Manager";
    public static final String ROLE_WORKER = "Worker";
    public static final String STATUS_ACCEPTING = "ACCEPTING";
    public static final String STATUS_TERMINATING = "TERMINATING";

    // ---- AMI --------------------------------------------------------------------------------
    /** Name prefix of the pre-baked AMI produced by scripts/build-ami.sh. */
    public static final String AMI_NAME_PREFIX = APP + "-base";
    /** Fallback when no pre-baked AMI exists: stock Ubuntu 24.04 (Canonical), deps installed at boot. */
    public static final String UBUNTU_OWNER = "099720109477";
    public static final String UBUNTU_NAME_PATTERN = "ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-amd64-server-*";

    // ---- S3 layout (everything lives under one folder so it can be removed with one command) --
    public static final String S3_ROOT = "ocr/";
    public static final String JAR_KEY = S3_ROOT + "code/dsp-ocr.jar";

    public static String jobPrefix(String jobId) { return S3_ROOT + "jobs/" + jobId + "/"; }
    public static String jobInputKey(String jobId) { return jobPrefix(jobId) + "input.txt"; }
    public static String jobSummaryKey(String jobId) { return jobPrefix(jobId) + "summary.json"; }
    public static String jobTextKey(String jobId, String name) { return jobPrefix(jobId) + "texts/" + name + ".txt"; }
    /** Every image result is also saved here by the worker, so a new or restarted manager does not redo it. */
    public static String jobResultsPrefix(String jobId) { return jobPrefix(jobId) + "results/"; }
    public static String jobResultKey(String jobId, String name) { return jobResultsPrefix(jobId) + name + ".json"; }
    public static String managerClientsPrefix(String managerId) { return S3_ROOT + "managers/" + managerId + "/clients/"; }
    public static String clientMarkerKey(String managerId, String jobId) { return managerClientsPrefix(managerId) + jobId; }
    public static String managerLogKey(String managerId) { return S3_ROOT + "logs/manager-" + managerId + ".log"; }
    /** Where the user-data script writes the node's log (see userdata/node.sh.tmpl). */
    public static final String NODE_LOG_FILE = "/var/log/dsp-ocr.log";

    // ---- SQS queue names ---------------------------------------------------------------------
    public static String managerInboxQueue(String managerId) { return APP + "-mgr-" + managerId + "-in"; }
    public static String managerTasksQueue(String managerId) { return APP + "-mgr-" + managerId + "-tasks"; }
    public static String managerResultsQueue(String managerId) { return APP + "-mgr-" + managerId + "-results"; }
    public static String clientReplyQueue(String jobId) { return APP + "-client-" + jobId; }

    // ---- timings (seconds) ---------------------------------------------------------------------
    /** SQS long polling: fewer empty receives = cheaper, and no busy waiting. */
    public static final int LONG_POLL_SECONDS = 20;
    /** Image task visibility; a worker extends it while it is still working on the image. */
    public static final int TASK_VISIBILITY = 60;
    public static final int TASK_HEARTBEAT_EVERY = 25;
    /** After this long a task is considered stuck: stop extending so another worker can retry it. */
    public static final int TASK_MAX_PROCESSING = 180;
    /** A task received more than this many times is reported as failed instead of retried forever. */
    public static final int TASK_MAX_RECEIVES = 3;
    /** A new-task message stays in flight (heartbeat) until the job is done, so a crashed manager JVM resumes it. */
    public static final int INBOX_VISIBILITY = 120;
    public static final int INBOX_HEARTBEAT_EVERY = 60;
    public static final int RESULTS_VISIBILITY = 60;
    public static final int REPLY_VISIBILITY = 30;
    public static final int SCALER_PERIOD = 15;
    /** Workers of a manager with no active job for this long are terminated (saves money). */
    public static final int IDLE_WORKERS_GRACE = 60;
    /** How often a waiting local app checks that its manager instance is still alive. */
    public static final int CLIENT_HEALTH_CHECK_EVERY = 30;
    /** How often a worker checks that its manager's instance still exists (orphaned workers power off). */
    public static final int WORKER_MANAGER_CHECK_EVERY = 60;
    /** How many managers a local app tries before giving up. */
    public static final int CLIENT_MAX_ATTEMPTS = 3;

    // ---- sizes ---------------------------------------------------------------------------------
    /** OCR texts larger than this are stored in S3 and only referenced from the SQS message. */
    public static final int MAX_INLINE_TEXT_BYTES = 200_000;
    /** Hard limit of instances (managers + workers) we ever run - see the assignment. */
    public static final int HARD_INSTANCE_LIMIT = 19;
    /**
     * Default limit: the AWS Academy lab used for this assignment terminates any instance beyond 9
     * concurrently running ones (observed), so by default we never go above 9. OCR_MAX_INSTANCES raises it (max 19).
     */
    public static final int DEFAULT_INSTANCE_LIMIT = 9;

    // ---- environment overridable --------------------------------------------------------------
    public static Region region() {
        String env = env("OCR_REGION", null);
        if (env != null) return Region.of(env);
        try {
            return new DefaultAwsRegionProviderChain().getRegion();
        } catch (RuntimeException e) {
            return Region.US_EAST_1;
        }
    }

    public static String instanceType() { return env("OCR_INSTANCE_TYPE", "t2.micro"); }

    public static String instanceProfile() { return env("OCR_INSTANCE_PROFILE", "LabInstanceProfile"); }

    /** Optional EC2 key pair (only for debugging with SSH); none by default. */
    public static String keyName() { return env("OCR_KEY_NAME", null); }

    public static int maxInstances() {
        int v = Integer.parseInt(env("OCR_MAX_INSTANCES", String.valueOf(DEFAULT_INSTANCE_LIMIT)));
        return Math.max(1, Math.min(v, HARD_INSTANCE_LIMIT));
    }

    public static String bucket(String accountId) { return env("OCR_BUCKET", APP + "-" + accountId); }

    /** Explicit AMI id (skips the AMI lookup). */
    public static String amiOverride() { return env("OCR_AMI", null); }

    /** Dev mode: the local app talks to a manager running on this computer with this id. */
    public static String devManagerId() { return env("OCR_DEV_MANAGER", null); }

    public static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v.trim();
    }
}
