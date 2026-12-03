package dsp.ocr.manager;

import dsp.ocr.common.Messages.ImageResult;
import dsp.ocr.common.Summary;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * State of one client's request inside the manager. Thread safe: results are recorded by several
 * poller threads concurrently. Recording is idempotent (SQS delivers at least once, so the same
 * result may arrive twice) and a job is completed exactly once.
 */
public final class Job {
    private record Outcome(String text, String textKey, String error) {}

    private final String jobId;
    private final String inputKey;
    private final String replyQueueUrl;
    private final int filesPerWorker;
    private final long createdAtNanos = System.nanoTime();
    private volatile String inboxReceipt;

    private volatile List<String> lines = List.of();
    private volatile List<String> uniqueUrls = List.of();
    private volatile Set<String> uniqueSet = Set.of();
    private final ConcurrentHashMap<String, Outcome> outcomes = new ConcurrentHashMap<>();
    private volatile boolean initialized;
    private volatile boolean dispatched;
    private final AtomicBoolean completing = new AtomicBoolean();

    public Job(String jobId, String inputKey, String replyQueueUrl, int filesPerWorker, String inboxReceipt) {
        this.jobId = jobId;
        this.inputKey = inputKey;
        this.replyQueueUrl = replyQueueUrl;
        this.filesPerWorker = Math.max(1, filesPerWorker);
        this.inboxReceipt = inboxReceipt;
    }

    /** One URL per line; surrounding spaces and blank lines are ignored. */
    public static List<String> parseInput(String content) {
        return content.lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * Remembers all lines (the summary has one entry per line, in order) but each distinct URL is
     * sent to the workers once: the sample input repeats URLs, and OCR-ing an image twice wastes money.
     */
    public void initialize(List<String> inputLines) {
        this.lines = List.copyOf(inputLines);
        this.uniqueUrls = List.copyOf(new LinkedHashSet<>(inputLines));
        this.uniqueSet = Set.copyOf(uniqueUrls);
        this.initialized = true;
    }

    public void markDispatched() { this.dispatched = true; }

    /** @return true if this was the first result for that URL */
    public boolean record(ImageResult r) {
        if (!uniqueSet.contains(r.url())) return false;
        return outcomes.putIfAbsent(r.url(), new Outcome(r.text(), r.textKey(), r.error())) == null;
    }

    /** Distinct URLs (input order) that have no result yet - the ones that still have to be sent to workers. */
    public List<String> pendingUrls() {
        return uniqueUrls.stream().filter(url -> !outcomes.containsKey(url)).toList();
    }

    public int outstanding() { return uniqueUrls.size() - outcomes.size(); }

    public boolean isComplete() { return dispatched && outstanding() == 0; }

    /** Workers this job asks for: one per {@code n} still-unprocessed images. */
    public int requiredWorkers() {
        int left = initialized ? outstanding() : 0;
        return left == 0 ? 0 : (left + filesPerWorker - 1) / filesPerWorker;
    }

    /** Only one thread gets {@code true}; that thread builds and sends the summary. */
    public boolean startCompleting() { return completing.compareAndSet(false, true); }

    public void completionFailed() { completing.set(false); }

    /** Summary in input order; duplicate lines share the result of their URL. */
    public Summary toSummary(Function<String, String> loadTextFromS3) {
        List<Summary.Entry> entries = new ArrayList<>(lines.size());
        for (String url : lines) {
            Outcome o = outcomes.get(url);
            if (o == null) {
                entries.add(new Summary.Entry(url, null, "No result"));
            } else if (o.error() != null) {
                entries.add(new Summary.Entry(url, null, o.error()));
            } else {
                String text = o.text() != null ? o.text() : (o.textKey() != null ? loadTextFromS3.apply(o.textKey()) : "");
                entries.add(new Summary.Entry(url, text, null));
            }
        }
        return new Summary(jobId, entries);
    }

    public String jobId() { return jobId; }
    public String inputKey() { return inputKey; }
    public String replyQueueUrl() { return replyQueueUrl; }
    public int filesPerWorker() { return filesPerWorker; }
    public List<String> uniqueUrls() { return uniqueUrls; }
    public int lineCount() { return lines.size(); }
    public boolean isInitialized() { return initialized; }
    public String inboxReceipt() { return inboxReceipt; }
    public void inboxReceipt(String receipt) { this.inboxReceipt = receipt; }
    public long ageMillis() { return (System.nanoTime() - createdAtNanos) / 1_000_000; }
}
