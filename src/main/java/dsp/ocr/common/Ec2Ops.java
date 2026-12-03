package dsp.ocr.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.HttpTokensState;
import software.amazon.awssdk.services.ec2.model.Image;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceMetadataEndpointState;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.ec2.model.ShutdownBehavior;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** EC2 operations: finding our nodes by tag, launching and terminating them, picking the AMI. */
public final class Ec2Ops {
    private static final Logger log = LoggerFactory.getLogger(Ec2Ops.class);
    /** Errors that mean "too many instances right now": we retry with fewer, and finally run with what we have. */
    private static final Set<String> CAPACITY_ERRORS = Set.of(
            "InstanceLimitExceeded", "VcpuLimitExceeded", "InsufficientInstanceCapacity",
            "InsufficientCapacity", "RequestLimitExceeded");

    public record AmiChoice(String imageId, boolean prebaked, String description) {}

    /** Everything needed to start nodes of one role. */
    public record LaunchSpec(String role, String managerId, String userData, String imageId,
                             String instanceType, String instanceProfile, String keyName) {}

    private final Ec2Client ec2;

    public Ec2Ops(Ec2Client ec2) {
        this.ec2 = ec2;
    }

    /** Our pending/running instances, optionally only of one role and/or one manager. */
    public List<Instance> findActive(String role, String managerId) {
        List<Filter> filters = new ArrayList<>();
        filters.add(Filter.builder().name("tag:" + Config.TAG_APP).values(Config.APP).build());
        filters.add(Filter.builder().name("instance-state-name").values("pending", "running").build());
        if (role != null) filters.add(Filter.builder().name("tag:" + Config.TAG_ROLE).values(role).build());
        if (managerId != null) filters.add(Filter.builder().name("tag:" + Config.TAG_MANAGER_ID).values(managerId).build());
        List<Instance> result = new ArrayList<>();
        ec2.describeInstancesPaginator(r -> r.filters(filters))
                .reservations().forEach(res -> result.addAll(res.instances()));
        return result;
    }

    /** All our managers and workers that are currently pending or running (the instance cap counts these). */
    public int countActive() {
        return findActive(null, null).size();
    }

    /** "pending", "running", "shutting-down", "terminated", ... or empty if EC2 does not know the instance. */
    public Optional<String> state(String instanceId) {
        try {
            return ec2.describeInstances(r -> r.instanceIds(instanceId)).reservations().stream()
                    .flatMap(r -> r.instances().stream())
                    .findFirst().map(i -> i.state().nameAsString());
        } catch (Ec2Exception e) {
            if ("InvalidInstanceID.NotFound".equals(code(e)) || "InvalidInstanceID.Malformed".equals(code(e))) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /** Which of the given instances are shutting down / terminated / stopped (unknown ids are skipped). */
    public List<String> endedAmong(Collection<String> instanceIds) {
        List<String> ended = new ArrayList<>();
        // a filter (unlike InstanceIds) does not fail on ids EC2 does not know yet
        ec2.describeInstancesPaginator(r -> r.filters(Filter.builder().name("instance-id").values(instanceIds).build()))
                .reservations().forEach(res -> res.instances().forEach(i -> {
                    if (!isAlive(i.state().nameAsString())) ended.add(i.instanceId());
                }));
        return ended;
    }

    public static boolean isAlive(String state) {
        return "pending".equals(state) || "running".equals(state);
    }

    public static Map<String, String> tags(Instance instance) {
        Map<String, String> map = new LinkedHashMap<>();
        for (Tag t : instance.tags()) map.put(t.key(), t.value());
        return map;
    }

    public Optional<String> tag(String instanceId, String key) {
        return ec2.describeTags(r -> r.filters(
                        Filter.builder().name("resource-id").values(instanceId).build(),
                        Filter.builder().name("key").values(key).build()))
                .tags().stream().findFirst().map(t -> t.value());
    }

    public void setTag(String instanceId, String key, String value) {
        ec2.createTags(r -> r.resources(instanceId).tags(Tag.builder().key(key).value(value).build()));
    }

    /**
     * Launches up to {@code count} nodes. If AWS refuses because of account limits we retry with fewer
     * instances; the returned list holds the ids that were actually started (possibly empty).
     */
    public List<String> launch(LaunchSpec spec, int count) {
        int want = count;
        while (want > 0) {
            try {
                RunInstancesRequest request = buildRequest(spec, want);
                List<String> ids = ec2.runInstances(request).instances().stream().map(Instance::instanceId).toList();
                log.info("Launched {} {} node(s): {}", ids.size(), spec.role(), ids);
                return ids;
            } catch (Ec2Exception e) {
                if (CAPACITY_ERRORS.contains(code(e)) && want > 1) {
                    log.warn("Launching {} {}s refused ({}), retrying with {}", want, spec.role(), code(e), want / 2);
                    want /= 2;
                } else {
                    log.error("Could not launch {} node(s): {} {}", spec.role(), code(e), e.awsErrorDetails().errorMessage());
                    return List.of();
                }
            }
        }
        return List.of();
    }

    private RunInstancesRequest buildRequest(LaunchSpec spec, int count) {
        List<Tag> tags = new ArrayList<>();
        tags.add(newTag(Config.TAG_APP, Config.APP));
        tags.add(newTag(Config.TAG_ROLE, spec.role()));
        tags.add(newTag(Config.TAG_NAME, Config.APP + "-" + spec.role().toLowerCase()));
        if (spec.managerId() != null) tags.add(newTag(Config.TAG_MANAGER_ID, spec.managerId()));
        if (Config.ROLE_MANAGER.equals(spec.role())) tags.add(newTag(Config.TAG_STATUS, Config.STATUS_ACCEPTING));

        RunInstancesRequest.Builder b = RunInstancesRequest.builder()
                .imageId(spec.imageId())
                .instanceType(spec.instanceType())
                .minCount(1)
                .maxCount(count)
                .iamInstanceProfile(p -> p.name(spec.instanceProfile()))
                .userData(UserData.base64(spec.userData()))
                // a node that finishes (or gives up) powers off -> it is terminated, never left stopped
                .instanceInitiatedShutdownBehavior(ShutdownBehavior.TERMINATE)
                // IMDSv2 only: role credentials cannot be read with a simple (SSRF-able) GET
                .metadataOptions(m -> m.httpTokens(HttpTokensState.REQUIRED).httpEndpoint(InstanceMetadataEndpointState.ENABLED))
                .tagSpecifications(
                        TagSpecification.builder().resourceType(ResourceType.INSTANCE).tags(tags).build(),
                        TagSpecification.builder().resourceType(ResourceType.VOLUME).tags(newTag(Config.TAG_APP, Config.APP)).build());
        if (spec.keyName() != null) b.keyName(spec.keyName());
        return b.build();
    }

    public void terminate(Collection<String> instanceIds) {
        if (instanceIds.isEmpty()) return;
        ec2.terminateInstances(r -> r.instanceIds(instanceIds));
        log.info("Terminating {}", instanceIds);
    }

    /**
     * Pre-baked AMI (our newest "dsp-ocr-base-*" image) when one exists; otherwise the newest stock
     * Ubuntu 24.04 image, in which case the user-data installs Java + Tesseract on every boot.
     */
    public AmiChoice resolveAmi() {
        String override = Config.amiOverride();
        if (override != null) {
            boolean prebaked = !"false".equalsIgnoreCase(Config.env("OCR_AMI_PREBAKED", "true"));
            return new AmiChoice(override, prebaked, "OCR_AMI override");
        }
        Optional<Image> own = newest(ec2.describeImages(r -> r.owners("self").filters(
                Filter.builder().name("name").values(Config.AMI_NAME_PREFIX + "-*").build(),
                Filter.builder().name("state").values("available").build())).images());
        if (own.isPresent()) {
            return new AmiChoice(own.get().imageId(), true, own.get().name());
        }
        Image ubuntu = newest(ec2.describeImages(r -> r.owners(Config.UBUNTU_OWNER).filters(
                        Filter.builder().name("name").values(Config.UBUNTU_NAME_PATTERN).build(),
                        Filter.builder().name("state").values("available").build())).images())
                .orElseThrow(() -> new IllegalStateException("no Ubuntu 24.04 AMI found in this region"));
        return new AmiChoice(ubuntu.imageId(), false, ubuntu.name());
    }

    private static Optional<Image> newest(List<Image> images) {
        return images.stream().max(Comparator.comparing(Image::creationDate));
    }

    private static Tag newTag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static String code(Ec2Exception e) {
        return e.awsErrorDetails() == null ? "" : e.awsErrorDetails().errorCode();
    }
}
