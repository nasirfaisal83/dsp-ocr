# DSP-OCR in the Cloud


A distributed OCR system on AWS: a **local application** uploads a list of image URLs, a **manager**
on EC2 splits it into one task per image, **workers** on EC2 download each image and run Tesseract OCR,
and the local application turns the manager's summary into an HTML page (image + text, or
`<link> <short error>` for images that could not be processed).

---

## 1. How to run

### Prerequisites (local computer)
* Java 17+ and Maven 3.9 (to build), AWS CLI v2 (only for the helper scripts).
* AWS credentials in `~/.aws/credentials` and region in `~/.aws/config`
  (AWS Academy: copy the "AWS CLI" block from the lab's *AWS Details* page; the session lasts ~4 hours).
* Tesseract is **not** needed locally (only to run the OCR unit test / a local worker).

### Build
```bash
mvn package            # runs the unit tests, produces target/dsp-ocr.jar (one jar for all three roles)
```

### One-time: bake the AMI (recommended)
```bash
./scripts/build-ami.sh # Ubuntu 24.04 + Java 21 + Tesseract 5 (eng) + AWS CLI v2 -> AMI "dsp-ocr-base-<date>"
```
If AMI creation is not allowed, skip this step: the system automatically falls back to the stock
Ubuntu 24.04 AMI and its user-data script installs the same packages at every boot (slower start).

### Run
```bash
java -jar target/dsp-ocr.jar inputFileName outputFileName manager-clients-n worker-files-n [terminate]
# example (the run reported in §10):
java -jar target/dsp-ocr.jar input_example output.html 2 3 terminate
```
* `manager-clients-n` – maximum number of clients a manager serves at once (see §4).
* `worker-files-n` (n) – one worker per n images.
* `terminate` – after receiving its result, tell the manager to shut everything down.

That single command uploads the jar to S3 if needed, finds or starts the manager, and so on. Nothing
else has to be deployed by hand.

### Helper scripts
| Script | What it does |
|---|---|
| `scripts/status.sh` | lists every `dsp-ocr` instance, queue, S3 object and AMI (verify that all is shut down) |
| `scripts/cleanup.sh [--all] [-y]` | terminates all `dsp-ocr` instances, deletes all `dsp-ocr-*` queues and job files; `--all` also deletes the bucket and AMIs |
| `scripts/build-ami.sh` | bakes the AMI (above) |
| `java -cp target/dsp-ocr.jar dsp.ocr.worker.OcrOnce URL...` | OCRs images exactly like a worker, without AWS (diagnostics) |

### Optional environment variables
`OCR_REGION`, `OCR_INSTANCE_TYPE` (default `t2.micro`), `OCR_MAX_INSTANCES` (default 9, hard maximum 19; see §4),
`OCR_INSTANCE_PROFILE` (default `LabInstanceProfile`), `OCR_BUCKET` (default `dsp-ocr-<account id>`),
`OCR_AMI` (force an AMI), `OCR_KEY_NAME` (attach an SSH key pair, for debugging only).

### Running everything on your own computer (development mode)
Uses the real S3/SQS but no EC2. Each in its own terminal:
```bash
java -cp target/dsp-ocr.jar dsp.ocr.manager.Manager --bucket dsp-ocr-<account> --local-id dev
java -cp target/dsp-ocr.jar dsp.ocr.worker.Worker  --bucket dsp-ocr-<account> --manager-id dev
OCR_DEV_MANAGER=dev java -jar target/dsp-ocr.jar input_example out.html 1 5 terminate
```

---

## 2. Architecture

```
 Local app(s)                    AWS                                            EC2
 ────────────                    ───                                            ───
 1 upload input ───────────────► S3  ocr/jobs/<job>/input.txt ──────(4)──────►  Manager <iid>
 3 find/start manager (EC2 tags + S3 client markers)                           │  │   ▲
 2 NEW_TASK ───────────────────► SQS dsp-ocr-mgr-<iid>-in ──────────────────►  │  │   │
                                 SQS dsp-ocr-mgr-<iid>-tasks ◄──(5) 1 msg/URL──┘  │   │
                                        │  (7) all workers take from this queue   │6  │11
                                        ▼                                         ▼   │
                                  Worker  Worker  Worker  ◄── (8) download from the Internet
                                        │ (9) Tesseract OCR                           │
                                        └─(10)─► SQS dsp-ocr-mgr-<iid>-results ───────┘
 14 wait on own queue ◄───────── SQS dsp-ocr-client-<job> ◄─(13) DONE ─── Manager
 15 download summary ◄────────── S3  ocr/jobs/<job>/summary.json ◄─(12)─── Manager
 16 write HTML;  17 [terminate] ─► SQS dsp-ocr-mgr-<iid>-in (TERMINATE)
```
(The numbers are the steps of the assignment's "System Summary".)

### 2.1 Queues and messages
| Queue | Writer → reader | Messages |
|---|---|---|
| `dsp-ocr-mgr-<iid>-in` (one per manager) | local apps → that manager | `NEW_TASK {jobId, inputKey, replyQueueUrl, n}`, `TERMINATE` |
| `dsp-ocr-mgr-<iid>-tasks` (one per manager) | manager → all its workers | `ImageTask {jobId, url}` ("new image task") |
| `dsp-ocr-mgr-<iid>-results` (one per manager) | workers → manager | `ImageResult {jobId, url, text \| textKey \| error}` ("done OCR") |
| `dsp-ocr-client-<jobId>` (one per client) | manager → that client | `DONE {summaryKey}` ("done"), `REJECTED`, `FAILED` |

Why this layout:
* **Separate queues per message type and direction**: no component ever reads a message meant for
  someone else. There is no filtering, re-queuing or "not mine, put it back".
* **One inbox per manager**: managers are chosen by load (manager-clients-n), so a client must be able
  to address *that* manager. The queue name is derived from the instance id, so the client can create the
  inbox right after launching the manager. The request waits there while the instance boots.
* **One reply queue per client**: with a shared "done" queue, every client would receive (and have to
  return) the other clients' messages, which breaks at scale. A private queue costs nothing when idle
  and is deleted at the end (also on Ctrl-C).
* **One task queue shared by all workers of a manager**, as required: a manager starts one worker per n
  images, but does not assign images to workers. Each worker thread receives **one message at a time**, so
  a fast worker simply takes more tasks and no worker hoards work that an idle worker could do.
* Standard (not FIFO) queues: practically unlimited throughput. Their at-least-once delivery is handled
  by idempotent processing (§6).
* All receives use **long polling (20 s)**: no busy waiting and far fewer (billed) empty receives.
  Sends and deletes of many messages use the **batch APIs** (10 per request).

### 2.2 S3 layout (private bucket `dsp-ocr-<account id>`, everything under the folder `ocr/`)
```
ocr/code/dsp-ocr.jar                     application jar the nodes download at boot (uploaded only if changed, SHA-256)
ocr/jobs/<jobId>/input.txt               the client's input file
ocr/jobs/<jobId>/summary.json            the manager's summary (one entry per input line, in order)
ocr/jobs/<jobId>/texts/<sha1>.txt        only for OCR texts too large for an SQS message (> 200 KB)
ocr/jobs/<jobId>/results/<sha1>.json     every image's result, saved by the worker (a manager that takes over the job skips these images)
ocr/managers/<iid>/clients/<jobId>       0-byte marker = "this manager is serving this client"
ocr/logs/manager-<iid>.log               the manager's log, uploaded by the manager just before it terminates itself
```
The local app deletes `ocr/jobs/<jobId>/` once it has written the HTML, and the manager deletes its
markers. `scripts/cleanup.sh` (or `aws s3 rm s3://dsp-ocr-<account>/ocr --recursive`) removes everything.

---

## 3. The three components

### Local application (`dsp.ocr.LocalApp`)
1. Validates the arguments, creates the bucket on first use, and uploads its own jar if S3 does not
   have this build yet.
2. Uploads the input file and creates its private reply queue.
3. Finds an **available manager** (§4) or starts a new one, writes its client marker, and sends `NEW_TASK`.
4. Waits on its reply queue (long polling). Every 30 s it checks that its manager instance is still
   pending/running. If the manager died, rejected the job (it is terminating) or its inbox is gone, the
   app **fails over**: it picks or starts another manager and resubmits the same job (up to 3 managers).
   If the manager died, the app also deletes that manager's queues (a dead manager cannot).
5. On `DONE` it downloads the summary, writes the HTML file, and deletes its queue and job files.
6. With `terminate`, it sends `TERMINATE` to the manager it used.

The HTML has the same structure as the sample output: `<p><a href=URL><img src=URL></a><br>text</p>`,
with the image linking to the original. A failure is shown as `<p><a href=URL>URL</a> short error</p>`.
All OCR text is HTML-escaped, and only http(s) URLs become links.

### Manager (`dsp.ocr.manager.Manager`)
* Reads `NEW_TASK`s and hands each job to a **setup thread pool**. Setup downloads the input from S3,
  loads any results already saved for this job (`ocr/jobs/<jobId>/results/`, present only if the job is
  being resumed after a manager died or restarted), and sends one `ImageTask` per distinct URL that is
  not done yet (batched).
* Duplicate lines are OCR'd **once**: the sample input lists 24 lines but only 10 distinct images. The
  summary still has one entry per line, in input order.
* **Result poller threads** collect `ImageResult`s for all jobs at once. When a job's last image arrives, a
  **completion thread** writes `summary.json`, uploads it, sends `DONE` to that client, and deletes the
  client's marker.
* **Scaler** (every 15 s and on every new job): `m = Σ over active jobs ceil(unprocessed images / n)`.
  With `k` running workers it starts `m − k` more, but only if the total number of our instances (all
  managers and workers) stays within the limit (§4). Because it runs periodically, it also **replaces
  workers that died**. When a manager has had no job for 60 s, it terminates its idle workers so they stop
  costing money.
* `TERMINATE`: the manager tags itself `Status=TERMINATING` (so no client picks it) and answers new
  tasks with `REJECTED` (that client fails over to another manager). It finishes and answers every job it
  already accepted, then terminates its workers, deletes its queues and markers, and terminates its own
  instance.
* The manager never downloads images, runs OCR or builds HTML: it only coordinates.

### Worker (`dsp.ocr.worker.Worker`)
Repeatedly: receive one task → download the image (timeouts, redirects, 20 MB cap) → decode (PNG/JPEG/GIF)
→ OCR with Tesseract (transparent pixels flattened onto white, small images upscaled 2× for accuracy) →
save the result on S3 (`ocr/jobs/<jobId>/results/`) → send the result to the manager → **only then**
delete the task. The S3 copy is what lets a new manager skip finished images if this worker's manager
dies (§6); it costs one small S3 write per image (about $0.005 per 1,000 images). Every 60 s the worker also checks that its manager's instance still exists; if it is gone,
the worker stops and its node powers off. Any exception becomes a result
with a short description (e.g. `HTTP 404 Not Found`, `Unknown host: ...`, `Not a supported image
(content type: text/html)`), and the worker continues with the next message.

OCR engine: Tesseract 5 through **tess4j 5.20.0**, using its `TessAPI` (the Tesseract C API). The image
is handed over as raw 8-bit gray pixels. tess4j's high-level `Tesseract` class converts images through
Leptonica bindings that need Leptonica ≥ 1.83, while Ubuntu 24.04 ships 1.82 (we found this on EC2: it
works on macOS/Homebrew, which has a newer Leptonica). Going through the C API avoids that dependency, and
each thread initializes the engine once instead of once per image. At start-up every worker runs a small
**OCR self-test**, so a broken node fails immediately instead of failing every image.

---

## 4. "Available" manager and manager-clients-n
A manager is **available** if it is a pending/running instance tagged `App=dsp-ocr, Role=Manager,
Status=ACCEPTING`, its inbox exists, and it serves **fewer than manager-clients-n clients**. The client
count is the number of marker objects under `ocr/managers/<iid>/clients/`. A client writes its marker
when it submits and the manager deletes it when it replies. S3 is strongly consistent, so the count is exact.
The local app uses the least-loaded available manager, otherwise it starts a new one. If the instance
limit leaves no room, it shares the least-loaded accepting manager instead of failing. Every manager has its own
workers (tagged `ManagerId=<iid>`), so terminating one manager never affects another manager's clients.

**Instance limit.** The assignment says never to run more than 19 instances. The AWS Academy lab we
ran in is stricter: it silently terminates every instance beyond **9** running at the same time. We saw it
kill 2 of 11 instances seconds after launch. So:
* the default limit is **9 instances in total** (managers + workers); `OCR_MAX_INSTANCES` raises it up to 19;
* before every launch the scaler counts **all** our pending/running instances, not just its own;
* if AWS still kills instances right after we launch them, the manager **learns** the account's real
  limit and stops launching above it, instead of fighting the lab;
* a refused `RunInstances` is retried with fewer instances.

---

## 5. Threads – where and why
| Component | Threads | Why |
|---|---|---|
| Local app | main thread only (+ a shutdown hook) | it has exactly one thing to do and must wait for its result anyway; long polling waits without spinning |
| Manager | 1 inbox thread, 4 setup, 3 result pollers, 2 completion, 2 scheduler | the manager's work is I/O (S3/SQS/EC2 calls), not CPU. Pools let many clients' jobs progress **simultaneously**: a slow input download or summary upload of one client never blocks another, and result polling for all jobs is shared. Pools are bounded, so a burst of clients cannot exhaust the 1 GB t2.micro. |
| Worker | 2 OCR threads, each with its **own** Tesseract instance, + 2 small background threads (task heartbeats, manager check) | OCR is CPU-bound and a t2.micro has 1 vCPU, so more threads would only thrash. Two threads overlap one image's network download with another image's OCR. Tesseract objects are not thread-safe, hence one per thread. |

Threads are a bad idea for CPU-bound work beyond the number of cores (worker), and where the
work is a single sequential wait (local app).

---

## 6. Fault tolerance and persistence
| What can go wrong | What happens |
|---|---|
| Worker dies mid-task | The task is deleted only after its result was sent, so after the visibility timeout (60 s) it reappears and another worker does it. The scaler sees fewer workers and starts a replacement. |
| Worker stalls / image takes long | While processing, the worker extends the task's visibility every 25 s, so slow-but-alive work is not duplicated. After 3 min it stops extending, so a hung task becomes visible to other workers. |
| Image server slow / flaky | Transient download errors (timeouts, connection resets, HTTP 429/5xx) are retried up to 3 times with back-off. Permanent ones (404, unknown host) are reported at once. |
| An image crashes every worker that touches it (poison message) | `ApproximateReceiveCount > 3`: the next worker reports "Gave up after 3 attempts …" instead of retrying forever, so the job still finishes. |
| Worker JVM crash / out of memory | `-XX:+ExitOnOutOfMemoryError` plus the user-data restart loop restart the JVM. After 10 crashes the node powers off and is terminated; the scaler replaces it. |
| Bad image / dead link / not an image | Reported per image as `<link> <short description>`. |
| Duplicate messages (SQS at-least-once) | The manager records the first result per (job, URL) and ignores the rest. A job completes exactly once (compare-and-set). |
| Manager JVM crash | The job's `NEW_TASK` message is **not deleted until the job is answered**. The manager keeps it invisible with a heartbeat while working, so after a crash SQS redelivers it and the restarted manager resumes the job: it loads the results the workers saved on S3 and queues only the images that are not done. The `TERMINATING` state is persisted as an EC2 tag and resumed after a restart. |
| Manager instance dies | The local app's 30 s health check notices, deletes the dead manager's queues, picks or starts another manager, and resubmits the same job (up to 3 managers). **Finished images are not redone**: every worker saves each result on S3 before sending it, and the new manager loads those and queues only the rest. The dead manager's workers stop (see "Orphaned workers"). |
| Client killed (Ctrl-C) | A shutdown hook deletes its reply queue and marker. The manager logs "client gone" and moves on. |
| Transient AWS errors / throttling | SDK retries plus our retry loops with back-off. Batch entries that failed are re-sent. |
| AWS refuses or kills instances (lab limits) | `RunInstances` is retried with fewer instances, and a limit AWS enforces is learned (§4); the system runs with what it got. |
| Workers keep dying (e.g. broken node image) | A worker whose OCR self-test fails exits with code 3 and its node powers off at once. The scaler launches at most 2 × limit workers per 15 minutes, so a crash loop cannot burn money forever. |
| Orphaned workers (their manager is gone) | Every 60 s a worker checks its manager's EC2 state. If the manager instance is gone (terminated / shutting down / stopped / unknown), or its queues were deleted, the worker exits and its node powers off (and is terminated). An AWS error during the check is never taken as "manager dead". |
| Node cannot download the jar | Retried 30 times, then the node powers off (and is terminated). |
| Every node finishes / gives up | User-data ends with `shutdown -h now` and instances are launched with `InstanceInitiatedShutdownBehavior=terminate`, so nothing is left running or stopped. |

---

## 7. Security
* **No credentials are stored or sent anywhere**: not in the code, the jar, the user-data or any message.
  * Local app: AWS SDK default provider chain (`~/.aws/credentials`).
  * EC2 nodes: launched with the IAM instance profile `LabInstanceProfile`. The SDK and AWS CLI get
    short-lived, automatically rotated role credentials from the instance metadata service.
  * **IMDSv2 is required** on every instance (session-token based), which blocks the classic SSRF
    credential theft.
* The bucket is **private** (Block Public Access) and never made public. Nodes and clients use the
  authenticated SDK/CLI. The HTML references only the original image URLs, not S3.
* Instances have **no inbound ports and no SSH key** (an SSH key can be enabled for debugging with `OCR_KEY_NAME`).
* User-data arguments are validated against a strict pattern (no shell injection). OCR text and URLs
  are HTML-escaped in the output, and `javascript:` style lines are never turned into links.

---

## 8. Scalability
* **Clients**: a manager serves at most manager-clients-n clients; more clients means more managers
  (horizontal scaling), each with its own queues and workers. Nothing is shared between managers except
  S3/SQS/EC2, which scale far beyond our needs.
* **Inside a manager**: memory is O(images of the active jobs) and work is spread over thread pools.
  Each client's messages go to its own reply queue, so per-client cost does not grow with the number of clients.
* **Workers**: proportional to the outstanding images (one per n), shared by that manager's concurrent jobs.
* **Limits**: this lab caps us at 9 instances (the assignment at 19), so with very many clients they share
  managers and workers and get answers more slowly, but correctly. For millions or billions of clients the same design
  holds with a larger instance cap. Known bottlenecks at that scale: EC2 `Describe*` API rate limits (we
  poll every 15 s per manager, and could switch to a registry) and S3 prefix request rates (markers are
  spread per manager).

## 9. Efficiency (time and money)
* Pre-baked AMI: nodes only download one jar at boot.
* Duplicate URLs are OCR'd once per job.
* Long polling and batched SQS calls keep request counts low.
* Idle workers are terminated after 60 s.
* Small `t2.micro` nodes (1 vCPU, 1 GiB, the cheapest type that runs Java + Tesseract comfortably); OCR
  scales out across nodes instead of up.
* Each worker thread keeps one initialized Tesseract engine, so the language model is loaded once per
  thread, not once per image.
* The output HTML is built by the local app, not the manager.

---

## 10. Results (measured on AWS, us-east-1)

### Sample input (`input_example`: 24 lines, 10 distinct URLs) – the submitted `output.html`
Command: `java -jar target/dsp-ocr.jar input_example output.html 2 3 terminate`

| | |
|---|---|
| AMI | `ami-06e95830b2f977d92` = `dsp-ocr-base-20261120-004605`, built by `scripts/build-ami.sh` (Ubuntu 24.04 LTS + OpenJDK 21 + Tesseract 5.3.4 + AWS CLI v2) |
| Instance type | manager and workers: `t2.micro` (1 vCPU, 1 GiB) |
| n (worker-files-n) | **3** → ceil(10 distinct images / 3) = **4 workers** |
| manager-clients-n | 2 |
| Total time (local app start → HTML written) | **85.2 s**: about 27 s manager boot, about 40 s worker boot, then the OCR (the manager logged 42.2 s from receiving the job to sending DONE). An earlier identical run took 79.4 s. |
| Output | `output.html`: 24 entries in input order. 12 lines (5 distinct images) with their text. 12 lines (5 distinct URLs) are dead links today and appear as `<link> HTTP 404 Not Found` / `<link> Connection failed`. |
| After `terminate` | manager and 4 workers terminated within 10 s, all queues deleted (`scripts/status.sh` shows nothing left) |

### Two clients at the same time + a worker killed mid-run
* Client A: `input_example` with n=1 (wants 10 workers). Client B started 15 s later: a test file of
  60 distinct URLs with n=10 and `terminate`. Both used manager-clients-n=2.
* B found A's manager **available** (1 client < 2) and used it. The manager set up both jobs **in parallel**
  (two setup threads, 0.1 s apart). It computed 10 + 6 = 16 required workers and started 8, keeping the
  total at the 9-instance limit.
* After about a minute one **busy worker was terminated** on purpose.
* Results: A finished in 77.0 s and its output is byte-identical to the
  single-client run. B finished in 69.9 s with all 60 entries; its only
  failures are identifont.com answering `HTTP 404` when a query string is appended. B's `terminate` then shut
  down the manager and all workers.
* In an earlier run of the same test, the killed worker held tasks (12 were in flight). B still completed all
  60 entries about 51 s later, when the visibility timeout made the dead worker's tasks visible again.

### Manager killed mid-run (finished images are kept)
* Input: 60 distinct image URLs, n=60 (one worker, so the job is slow enough to interrupt), `terminate`.
* When 7 results had been saved on S3, the **manager instance was terminated** from the AWS CLI.
* 5 s later the local app's health check saw it `shutting-down`. It deleted the dead manager's queues and
  started a new manager. The old worker was `shutting-down` 27 s after the kill.
* Until its queues were deleted, the old worker kept going, so 17 results were saved in total. The new
  manager logged `60 lines, 60 distinct images, 17 already done (saved on S3), 43 queued` and started one
  worker for the rest: the 17 finished images were **not** processed again.
* Output: all 60 entries, byte-identical to the output of the earlier 60-image run above. Total 211.7 s
  (two manager boots and two worker boots). After `terminate` nothing was left: 0 instances, 0 queues,
  0 job files.

### Problems found while running on AWS (and fixed)
* tess4j's high-level API needs Leptonica ≥ 1.83, but Ubuntu 24.04 has 1.82. We switched to the Tesseract
  C API (§3) and added the worker self-test.
* The lab silently terminates instances beyond 9. We added the default limit of 9 and the learned limit (§4).

---

## 11. Checklist of the mandatory questions
* **README / names / ids**: this file (fill in the table at the top).
* **Security**: §7. No credentials in plain text anywhere; role credentials, IMDSv2, private bucket.
* **Scalability**: §8.
* **Persistence / node dies / stalls / broken communication**: §6.
* **Threads**: §5.
* **More than one client at the same time**: tested, §10.
* **Do we understand the flow**: §2 diagram, numbered with the assignment's steps.
* **Termination**: §3 Manager. The manager terminates its workers, deletes its queues, and terminates
  itself. Every node also powers off into termination when its process ends. Verify with `scripts/status.sh`.
* **System limitations**: never more than 9 instances by default (19 at most), counting all managers and
  workers together; refused launches are retried smaller and a limit AWS enforces is learned; t2.micro sizing; the 256 KB SQS message limit is respected by moving big
  texts to S3; the 16 KB user-data limit is respected.
* **Are all workers working hard?** Every worker thread takes one message at a time from a shared queue,
  so work goes to whoever is free. A worker that started later or got easy images does less, but no one is
  idle while tasks wait. Idle workers are terminated.
* **Is the manager doing too much?** No: it only coordinates (no image download, OCR or HTML).
* **Distributed – does anything wait for another?** The local app has to wait for its own result.
  Otherwise no component blocks on another: the manager works on all jobs asynchronously, workers are
  independent and interchangeable, and everything communicates only through SQS/S3.

## 12. Source layout
```
src/main/java/dsp/ocr/LocalApp.java          local application (Main-Class)
src/main/java/dsp/ocr/local/                 manager selection, jar publishing, HTML output
src/main/java/dsp/ocr/manager/               Manager, Job (per-client state), WorkerScaler
src/main/java/dsp/ocr/worker/                Worker, ImageDownloader, OcrEngine (tess4j)
src/main/java/dsp/ocr/common/                config, AWS helpers (S3/SQS/EC2), messages, user-data
src/main/resources/userdata/node.sh.tmpl     EC2 bootstrap script (no credentials)
src/main/resources/bootstrap/install-deps.sh packages for the AMI (or for the no-AMI fallback)
src/test/java/...                            unit tests (incl. a real OCR test)
scripts/                                     build-ami, status, cleanup
```
