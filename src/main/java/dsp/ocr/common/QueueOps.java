package dsp.ocr.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.BatchResultErrorEntry;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** The SQS operations the system needs, with batching (cheaper: up to 10 messages per request). */
public final class QueueOps {
    private static final Logger log = LoggerFactory.getLogger(QueueOps.class);
    private static final int SQS_BATCH = 10;

    private final SqsClient sqs;

    public QueueOps(SqsClient sqs) {
        this.sqs = sqs;
    }

    /** Idempotent: returns the existing queue if it was already created with the same attributes. */
    public String getOrCreate(String name, int visibilityTimeoutSeconds) {
        Map<QueueAttributeName, String> attributes = Map.of(
                QueueAttributeName.VISIBILITY_TIMEOUT, String.valueOf(visibilityTimeoutSeconds),
                QueueAttributeName.RECEIVE_MESSAGE_WAIT_TIME_SECONDS, String.valueOf(Config.LONG_POLL_SECONDS));
        return sqs.createQueue(r -> r.queueName(name).attributes(attributes)).queueUrl();
    }

    /** Finds a queue without creating it (used to talk to a manager that might already be gone). */
    public Optional<String> lookup(String name) {
        try {
            return Optional.of(sqs.getQueueUrl(r -> r.queueName(name)).queueUrl());
        } catch (QueueDoesNotExistException e) {
            return Optional.empty();
        }
    }

    public void send(String queueUrl, Object message) {
        String body = Json.write(message);
        sqs.sendMessage(r -> r.queueUrl(queueUrl).messageBody(body));
    }

    /** Sends many messages, 10 per request, retrying entries that SQS reports as failed. */
    public void sendBatch(String queueUrl, List<?> messages) {
        for (int start = 0; start < messages.size(); start += SQS_BATCH) {
            List<?> chunk = messages.subList(start, Math.min(start + SQS_BATCH, messages.size()));
            List<SendMessageBatchRequestEntry> entries = new ArrayList<>();
            for (int i = 0; i < chunk.size(); i++) {
                entries.add(SendMessageBatchRequestEntry.builder()
                        .id(String.valueOf(i)).messageBody(Json.write(chunk.get(i))).build());
            }
            for (int attempt = 1; !entries.isEmpty(); attempt++) {
                List<SendMessageBatchRequestEntry> toSend = entries;
                SendMessageBatchResponse response = sqs.sendMessageBatch(r -> r.queueUrl(queueUrl).entries(toSend));
                if (response.failed().isEmpty()) break;
                if (attempt == 3) {
                    throw new IllegalStateException("SQS rejected batch entries: " + response.failed().stream()
                            .map(BatchResultErrorEntry::message).collect(Collectors.joining("; ")));
                }
                var failedIds = response.failed().stream().map(BatchResultErrorEntry::id).collect(Collectors.toSet());
                entries = toSend.stream().filter(e -> failedIds.contains(e.id())).collect(Collectors.toList());
                sleepQuietly(500L * attempt);
            }
        }
    }

    /** Long-polls a queue. Messages carry their ApproximateReceiveCount attribute. */
    public List<Message> receive(String queueUrl, int maxMessages, int waitSeconds) {
        return sqs.receiveMessage(r -> r.queueUrl(queueUrl)
                .maxNumberOfMessages(maxMessages)
                .waitTimeSeconds(waitSeconds)
                .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)).messages();
    }

    public static int receiveCount(Message m) {
        String v = m.attributes().get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT);
        try {
            return v == null ? 1 : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    public void delete(String queueUrl, String receiptHandle) {
        sqs.deleteMessage(r -> r.queueUrl(queueUrl).receiptHandle(receiptHandle));
    }

    public void deleteBatch(String queueUrl, List<Message> messages) {
        for (int start = 0; start < messages.size(); start += SQS_BATCH) {
            List<Message> chunk = messages.subList(start, Math.min(start + SQS_BATCH, messages.size()));
            List<DeleteMessageBatchRequestEntry> entries = new ArrayList<>();
            for (int i = 0; i < chunk.size(); i++) {
                entries.add(DeleteMessageBatchRequestEntry.builder()
                        .id(String.valueOf(i)).receiptHandle(chunk.get(i).receiptHandle()).build());
            }
            var response = sqs.deleteMessageBatch(r -> r.queueUrl(queueUrl).entries(entries));
            if (!response.failed().isEmpty()) {
                // not fatal: the message becomes visible again and is handled idempotently
                log.warn("{} message deletions failed on {}", response.failed().size(), queueUrl);
            }
        }
    }

    public void changeVisibility(String queueUrl, String receiptHandle, int seconds) {
        sqs.changeMessageVisibility(r -> r.queueUrl(queueUrl).receiptHandle(receiptHandle).visibilityTimeout(seconds));
    }

    public void deleteQueue(String queueUrl) {
        try {
            sqs.deleteQueue(r -> r.queueUrl(queueUrl));
        } catch (QueueDoesNotExistException e) {
            // already gone
        }
    }

    static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
