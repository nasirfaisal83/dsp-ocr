package dsp.ocr.common;

import software.amazon.awssdk.regions.Region;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Builds the bootstrap (user-data) scripts. They contain no credentials: the node downloads the jar
 * from the private bucket with its instance-profile role, then runs the manager/worker main class.
 */
public final class UserData {
    private static final Pattern SAFE_ARG = Pattern.compile("[A-Za-z0-9._:/=-]+");

    private UserData() {}

    public static final String MANAGER_CLASS = "dsp.ocr.manager.Manager";
    public static final String WORKER_CLASS = "dsp.ocr.worker.Worker";

    /** Settings a manager needs so it can start workers the same way it was started. */
    public record NodeSettings(Region region, String bucket, Ec2Ops.AmiChoice ami, String instanceType,
                               String instanceProfile, String keyName, int maxInstances) {

        public List<String> managerArgs() {
            List<String> args = new ArrayList<>(List.of(
                    "--region", region.id(), "--bucket", bucket,
                    "--ami", ami.imageId(), "--prebaked", String.valueOf(ami.prebaked()),
                    "--instance-type", instanceType, "--profile", instanceProfile,
                    "--max-instances", String.valueOf(maxInstances)));
            if (keyName != null) args.addAll(List.of("--key", keyName));
            return args;
        }

        public static NodeSettings fromArgs(Args a) {
            return new NodeSettings(Region.of(a.require("region")), a.require("bucket"),
                    new Ec2Ops.AmiChoice(a.require("ami"), Boolean.parseBoolean(a.get("prebaked", "true")), "from args"),
                    a.get("instance-type", "t2.micro"), a.get("profile", "LabInstanceProfile"),
                    a.get("key", null), Integer.parseInt(a.get("max-instances", String.valueOf(Config.HARD_INSTANCE_LIMIT))));
        }
    }

    public static String forManager(NodeSettings s) {
        // the manager is I/O bound and small: 384 MB heap on a 1 GB t2.micro
        return render("manager", MANAGER_CLASS, s.managerArgs(), "-Xmx384m", s);
    }

    public static String forWorker(NodeSettings s, String managerId, int threads) {
        List<String> args = List.of("--region", s.region().id(), "--bucket", s.bucket(),
                "--manager-id", managerId, "--threads", String.valueOf(threads));
        // leave room outside the heap for Tesseract's native memory
        return render("worker", WORKER_CLASS, args, "-Xmx384m", s);
    }

    static String render(String role, String mainClass, List<String> args, String heap, NodeSettings s) {
        for (String a : args) {
            if (!SAFE_ARG.matcher(a).matches()) throw new IllegalArgumentException("unsafe user-data argument: " + a);
        }
        String install = s.ami().prebaked()
                ? "# pre-baked AMI: Java, Tesseract and the AWS CLI are already installed"
                : "( " + stripShebang(resource("/bootstrap/install-deps.sh")) + " ) || echo '[bootstrap] dependency install failed'";
        return resource("/userdata/node.sh.tmpl")
                .replace("{{ROLE}}", role)
                .replace("{{INSTALL}}", install)
                .replace("{{BUCKET}}", s.bucket())
                .replace("{{JAR_KEY}}", Config.JAR_KEY)
                .replace("{{REGION}}", s.region().id())
                .replace("{{JVM_OPTS}}", heap + " -XX:+ExitOnOutOfMemoryError")
                .replace("{{MAIN_CLASS}}", mainClass)
                .replace("{{ARGS}}", String.join(" ", args));
    }

    public static String base64(String script) {
        return Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
    }

    static String resource(String path) {
        try (InputStream in = UserData.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("missing resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String stripShebang(String script) {
        return script.startsWith("#!") ? script.substring(script.indexOf('\n') + 1) : script;
    }
}
