package dsp.ocr.local;

import dsp.ocr.common.Config;
import dsp.ocr.common.Ec2Ops;
import dsp.ocr.common.QueueOps;
import dsp.ocr.common.S3Ops;
import dsp.ocr.common.UserData;
import dsp.ocr.common.UserData.NodeSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.ec2.model.Instance;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Finds an <b>available</b> manager - a pending/running manager instance that still accepts work
 * (tag Status=ACCEPTING) and currently serves fewer than manager-clients-n clients - or starts a new one.
 *
 * <p>"Clients served" = number of marker objects under {@code ocr/managers/<id>/clients/}: a local app
 * writes its marker when it submits a job and the manager deletes it when it sends the result
 * (S3 is strongly consistent, so the count is exact).
 */
public final class ManagerLocator {
    private static final Logger log = LoggerFactory.getLogger(ManagerLocator.class);

    public record Choice(String managerId, String inboxUrl, boolean launched) {}

    private final Ec2Ops ec2;
    private final QueueOps queues;
    private final S3Ops s3;
    private final NodeSettings settings;

    public ManagerLocator(Ec2Ops ec2, QueueOps queues, S3Ops s3, NodeSettings settings) {
        this.ec2 = ec2;
        this.queues = queues;
        this.s3 = s3;
        this.settings = settings;
    }

    public Choice acquire(int managerClientsN, Set<String> exclude) {
        Optional<Choice> available = find(managerClientsN, exclude);
        if (available.isPresent()) {
            log.info("Using available manager {}", available.get().managerId());
            return available.get();
        }
        if (ec2.countActive() >= settings.maxInstances()) {
            // cannot start another instance: share the least loaded manager rather than fail
            Optional<Choice> any = find(Integer.MAX_VALUE, exclude);
            if (any.isPresent()) {
                log.warn("Instance limit reached - using busy manager {}", any.get().managerId());
                return any.get();
            }
            throw new IllegalStateException("instance limit (" + settings.maxInstances() + ") reached and no manager is accepting jobs");
        }
        return launch();
    }

    private Optional<Choice> find(int managerClientsN, Set<String> exclude) {
        Choice best = null;
        int bestLoad = Integer.MAX_VALUE;
        for (Instance i : ec2.findActive(Config.ROLE_MANAGER, null)) {
            String id = i.instanceId();
            Map<String, String> tags = Ec2Ops.tags(i);
            if (exclude.contains(id) || !Config.STATUS_ACCEPTING.equals(tags.get(Config.TAG_STATUS))) continue;
            Optional<String> inbox = queues.lookup(Config.managerInboxQueue(id));
            if (inbox.isEmpty()) continue; // manager is gone or shutting down
            int load = s3.count(Config.managerClientsPrefix(id), managerClientsN == Integer.MAX_VALUE ? 1000 : managerClientsN);
            log.info("Manager {} ({}) serves {} client(s)", id, i.state().nameAsString(), load);
            if (load < managerClientsN && load < bestLoad) {
                best = new Choice(id, inbox.get(), false);
                bestLoad = load;
            }
        }
        return Optional.ofNullable(best);
    }

    private Choice launch() {
        log.info("No available manager - starting one ({}, AMI {} {})", settings.instanceType(),
                settings.ami().imageId(), settings.ami().prebaked() ? "pre-baked" : "stock Ubuntu, installing at boot");
        Ec2Ops.LaunchSpec spec = new Ec2Ops.LaunchSpec(Config.ROLE_MANAGER, null, UserData.forManager(settings),
                settings.ami().imageId(), settings.instanceType(), settings.instanceProfile(), settings.keyName());
        List<String> ids = ec2.launch(spec, 1);
        if (ids.isEmpty()) throw new IllegalStateException("could not start a manager instance");
        String id = ids.get(0);
        // create its inbox now so our request waits there while the instance boots
        String inbox = queues.getOrCreate(Config.managerInboxQueue(id), Config.INBOX_VISIBILITY);
        return new Choice(id, inbox, true);
    }
}
