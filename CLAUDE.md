# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

DSP Assignment 1, "OCR in the Cloud": a distributed OCR system on AWS (S3, SQS, EC2) built as one Java jar with three roles: local app, manager and worker. `README.md` is the assignment write-up. It covers the full design, fault-tolerance table, threading rationale and measured AWS runs (§10, which produced the committed `output.html`). When behavior changes, update the matching README section.

## Commands

```bash
mvn package                                   # tests + shaded jar target/dsp-ocr.jar (all three roles)
mvn package -DskipTests
mvn test
mvn test -Dtest=JobTest                       # one class
mvn test -Dtest='WorkerUnitTest#recognizesRenderedText'   # one method
java -cp target/dsp-ocr.jar dsp.ocr.worker.OcrOnce URL...  # OCR like a worker, no AWS
```

The tests are unit tests and never call AWS. `WorkerUnitTest#recognizesRenderedText` runs real Tesseract and is aborted (reported as skipped) when no native Tesseract is present. `OcrEngine` looks for `libtesseract` in `/usr/local/lib`, `/opt/homebrew/lib` and the Ubuntu lib directories, and for `eng.traineddata` via `TESSDATA_PREFIX` or the standard tessdata directories.

### Running against AWS (launches EC2 instances; costs money and lab time)
```bash
java -jar target/dsp-ocr.jar inputFile outputFile manager-clients-n worker-files-n [terminate]
./scripts/status.sh            # list every dsp-ocr instance, queue, S3 object and AMI
./scripts/cleanup.sh [--all] [-y]   # terminate and delete runtime resources (--all: also the bucket and AMIs)
./scripts/build-ami.sh         # bake Ubuntu 24.04 + Java 21 + Tesseract + AWS CLI AMI "dsp-ocr-base-*"
```
Dev mode uses real S3 and SQS but no EC2. Run each process in its own terminal:
```bash
java -cp target/dsp-ocr.jar dsp.ocr.manager.Manager --bucket dsp-ocr-<account> --local-id dev
java -cp target/dsp-ocr.jar dsp.ocr.worker.Worker  --bucket dsp-ocr-<account> --manager-id dev
OCR_DEV_MANAGER=dev java -jar target/dsp-ocr.jar input_example out.html 1 5 terminate
```
Environment overrides (all read in `common/Config.java`): `OCR_REGION`, `OCR_INSTANCE_TYPE`, `OCR_MAX_INSTANCES`, `OCR_INSTANCE_PROFILE`, `OCR_BUCKET`, `OCR_AMI`, `OCR_KEY_NAME`, `OCR_DEV_MANAGER`.

## Architecture

**How code reaches EC2.** `LocalApp` (the jar's Main-Class) uploads its own jar to `s3://<bucket>/ocr/code/dsp-ocr.jar` when the SHA-256 differs (`local/LocalSupport`). A node's user-data comes from `src/main/resources/userdata/node.sh.tmpl`, rendered by `common/UserData`. It downloads that jar and runs `java -cp app.jar dsp.ocr.manager.Manager|dsp.ocr.worker.Worker --flags`. Changes to Manager or Worker code therefore reach EC2 only after `mvn package` and a run from `target/dsp-ocr.jar`. Nodes that are already running keep their old jar. If no `dsp-ocr-base-*` AMI exists, the template inlines `bootstrap/install-deps.sh` and installs dependencies at every boot.

**Who launches what.** `local/ManagerLocator` picks the least-loaded manager that is tagged `Status=ACCEPTING` and serves fewer than manager-clients-n clients, or launches a new one. The client count is the number of S3 marker objects under `ocr/managers/<iid>/clients/`. The manager's `WorkerScaler` launches and terminates that manager's workers, which are tagged `ManagerId=<iid>`. Only these two classes start instances.

**Single source of truth.** `common/Config.java` holds every resource name (queue names derived from the manager's instance id or the job id, S3 key layout, EC2 tags), every timing (visibility timeouts, heartbeats, scaler period) and every limit. `common/Messages.java` defines the four JSON message records. Each queue carries one message type in one direction: the manager's `-in`, `-tasks` and `-results` queues, plus one `dsp-ocr-client-<jobId>` reply queue per client. Never add a "not mine, put it back" path.

**Invariants that the fault tolerance depends on:**
- Worker order per task: save result to S3 (`ocr/jobs/<job>/results/<sha1(url)>.json`), then send `ImageResult`, then delete the task. A manager that resumes a job loads the saved results and skips those images.
- The manager does not delete a job's `NEW_TASK` inbox message until it has replied. A heartbeat keeps the message invisible, so a crashed manager JVM gets the job redelivered.
- `manager/Job` records results idempotently (SQS delivers at least once) and completes exactly once via a compare-and-set. Each distinct URL is OCR'd once, but the summary has one entry per input line, in input order.
- Instance cap: the scaler counts **all** `App=dsp-ocr` instances (every manager and worker). The default cap is 9 because the AWS Academy lab kills instances beyond 9. The hard cap is 19. The scaler also learns a lower cap when AWS kills fresh launches.
- Process exit codes drive the bootstrap loop in `node.sh.tmpl`. `0` means finished on purpose. `3` means a fatal configuration problem (e.g. the OCR self-test failed), so the node does not retry. Any other code restarts the JVM, up to 10 crashes. The node then runs `shutdown -h`, and since instances launch with `InstanceInitiatedShutdownBehavior=terminate`, that terminates the instance.
- User-data contains no credentials (nodes use the `LabInstanceProfile` role via IMDSv2, which is required). Every user-data argument must match `UserData.SAFE_ARG` (`[A-Za-z0-9._:/=-]+`), and the rendered script must stay under EC2's 16 KB limit.
- OCR text over 200 KB goes to S3 and is sent by key (`textKey`) because of the SQS 256 KB message limit.

**OCR engine.** `worker/OcrEngine` deliberately calls tess4j's low-level `TessAPI` (the Tesseract C API) with raw 8-bit gray pixels. It does not use the high-level `Tesseract` class, which needs Leptonica ≥ 1.83, and Ubuntu 24.04 ships 1.82. A Tesseract handle is not thread-safe, so each worker thread owns one engine.

## Notes
- The code compiles with `maven.compiler.release=17`, so don't use Java 18+ APIs. Nodes run OpenJDK 21.
- Node logs go to `/var/log/dsp-ocr.log` and to the serial console (`aws ec2 get-console-output --instance-id ...`). A manager uploads its log to `ocr/logs/manager-<iid>.log` before it terminates itself.
- `.github/modernize/` holds GitHub Copilot app-modernization hook scripts. They are not part of the build, and the folder's own `.gitignore` keeps them out of git.
