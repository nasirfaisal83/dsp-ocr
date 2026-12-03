package dsp.ocr.manager;

import dsp.ocr.common.Config;
import dsp.ocr.common.Ec2Ops;
import dsp.ocr.common.UserData;
import dsp.ocr.common.UserData.NodeSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.ec2.model.Instance;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Starts and stops this manager's workers.
 *
 * <p>Required workers m = sum over active jobs of ceil(unprocessed images / n). With k workers running
 * the scaler starts m - k more ("if possible": the total number of our instances never exceeds the
 * configured limit - 9 by default, at most {@link Config#HARD_INSTANCE_LIMIT} = 19 - nor a limit AWS
 * turns out to enforce). Because it runs periodically it also replaces workers that died.
 * When the manager has had no job for {@link Config#IDLE_WORKERS_GRACE}s its workers are terminated.
 */
final class WorkerScaler {
    private static final Logger log = LoggerFactory.getLogger(WorkerScaler.class);
    /** EC2 describe calls are eventually consistent: remember our launches for a while. */
    private static final long RECENT_LAUNCH_MILLIS = 180_000;
    static final int THREADS_PER_WORKER = 2;
    /**
     * If workers keep dying (e.g. a broken image of the node), replacing them forever would burn money:
     * at most 2 x max-instances worker launches per 15 minutes.
     */
    private static final long LAUNCH_WINDOW_MILLIS = 15 * 60_000;

    private final Ec2Ops ec2;
    private final NodeSettings settings;
    private final String managerId;
    private final Supplier<Collection<Job>> jobs;
    private final Map<String, Long> recentLaunches = new HashMap<>();
    /** Launch times in the last {@link #LAUNCH_WINDOW_MILLIS}: a safety valve against crash loops. */
    private final Deque<Long> launchHistory = new ArrayDeque<>();
    private long idleSince = 0;
    /**
     * Instance limit learned at run time: some accounts (e.g. AWS Academy labs) silently terminate
     * instances above their own limit right after launch. We then stay at what survived.
     */
    private int learnedCap = Integer.MAX_VALUE;

    WorkerScaler(Ec2Ops ec2, NodeSettings settings, String managerId, Supplier<Collection<Job>> jobs) {
        this.ec2 = ec2;
        this.settings = settings;
        this.managerId = managerId;
        this.jobs = jobs;
    }

    static int requiredWorkers(Collection<Job> jobs) {
        return jobs.stream().mapToInt(Job::requiredWorkers).sum();
    }

    /** How many to start: m - k, bounded by the room left under the instance cap. */
    static int toLaunch(int required, int running, int totalInstances, int maxInstances) {
        int room = Math.max(0, maxInstances - totalInstances);
        return Math.max(0, Math.min(required - running, room));
    }

    synchronized void reconcile() {
        Collection<Job> active = jobs.get();
        int required = requiredWorkers(active);
        Set<String> mine = ids(ec2.findActive(Config.ROLE_WORKER, managerId));
        long now = System.currentTimeMillis();
        detectKilledLaunches(mine);
        recentLaunches.entrySet().removeIf(e -> mine.contains(e.getKey()) || now - e.getValue() > RECENT_LAUNCH_MILLIS);
        int running = mine.size() + recentLaunches.size();
        int cap = Math.min(settings.maxInstances(), learnedCap);

        if (required > running) {
            int total = ec2.countActive() + recentLaunches.size();
            int launch = toLaunch(required, running, total, cap);
            while (!launchHistory.isEmpty() && now - launchHistory.peekFirst() > LAUNCH_WINDOW_MILLIS) launchHistory.pollFirst();
            int budget = 2 * settings.maxInstances() - launchHistory.size();
            if (launch > budget) {
                log.error("Workers keep failing: {} launches in the last 15 minutes - not starting more for now", launchHistory.size());
                launch = Math.max(0, budget);
            }
            if (launch > 0) {
                log.info("Scaling: {} worker(s) required, {} running -> starting {}", required, running, launch);
                Ec2Ops.LaunchSpec spec = new Ec2Ops.LaunchSpec(Config.ROLE_WORKER, managerId,
                        UserData.forWorker(settings, managerId, THREADS_PER_WORKER), settings.ami().imageId(),
                        settings.instanceType(), settings.instanceProfile(), settings.keyName());
                for (String id : ec2.launch(spec, launch)) {
                    recentLaunches.put(id, now);
                    launchHistory.addLast(now);
                }
            } else if (budget > 0) {
                log.info("Scaling: {} worker(s) required, {} running, instance limit ({}) reached", required, running, cap);
            }
        }

        if (active.isEmpty()) {
            if (idleSince == 0) {
                idleSince = now;
            } else if (now - idleSince >= Config.IDLE_WORKERS_GRACE * 1000L && running > 0) {
                log.info("No jobs for {}s - terminating {} idle worker(s)", Config.IDLE_WORKERS_GRACE, running);
                terminateAll();
            }
        } else {
            idleSince = 0;
        }
    }

    /** Our own launches that are already shutting down/terminated were killed by AWS (account limit). */
    private void detectKilledLaunches(Set<String> mine) {
        List<String> unseen = recentLaunches.keySet().stream().filter(id -> !mine.contains(id)).toList();
        if (unseen.isEmpty()) return;
        List<String> killed = ec2.endedAmong(unseen);
        if (killed.isEmpty()) return;
        killed.forEach(recentLaunches::remove);
        // never below manager + 1 worker, so jobs can always progress
        learnedCap = Math.max(2, Math.min(learnedCap, ec2.countActive()));
        log.warn("AWS terminated {} just-launched worker(s) {} - this account allows about {} instances; not exceeding that",
                killed.size(), killed, learnedCap);
    }

    synchronized void terminateAll() {
        Set<String> all = new HashSet<>(ids(ec2.findActive(Config.ROLE_WORKER, managerId)));
        all.addAll(recentLaunches.keySet());
        ec2.terminate(all);
        recentLaunches.clear();
    }

    private static Set<String> ids(List<Instance> instances) {
        Set<String> s = new HashSet<>();
        for (Instance i : instances) s.add(i.instanceId());
        return s;
    }
}
