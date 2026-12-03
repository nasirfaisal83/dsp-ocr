package dsp.ocr.manager;

import dsp.ocr.common.Messages.ImageResult;
import dsp.ocr.common.Summary;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobTest {

    @Test
    void parseInputTrimsAndSkipsBlankLines() {
        assertEquals(List.of("http://a", "http://b"), Job.parseInput("  http://a \r\n\n\thttp://b\n   \n"));
    }

    @Test
    void duplicatesAreProcessedOnceButReportedPerLineInOrder() {
        Job job = new Job("j", "in", "reply", 2, "rh");
        job.initialize(List.of("u1", "u2", "u1", "u3", "u2"));
        assertEquals(List.of("u1", "u2", "u3"), job.uniqueUrls());
        job.markDispatched();

        assertTrue(job.record(ImageResult.ok("j", "u2", "two", "w")));
        assertTrue(job.record(ImageResult.failed("j", "u3", "HTTP 404 Not Found", "w")));
        assertFalse(job.isComplete());
        assertTrue(job.record(ImageResult.storedOnS3("j", "u1", "key-1", "w")));
        assertTrue(job.isComplete());

        Summary s = job.toSummary(key -> "big text from " + key);
        assertEquals(List.of("u1", "u2", "u1", "u3", "u2"), s.entries().stream().map(Summary.Entry::url).toList());
        assertEquals("big text from key-1", s.entries().get(0).text());
        assertEquals("two", s.entries().get(4).text());
        assertEquals("HTTP 404 Not Found", s.entries().get(3).error());
        assertNull(s.entries().get(3).text());
    }

    @Test
    void duplicateResultsAreIgnoredAndCompletionHappensOnce() {
        Job job = new Job("j", "in", "reply", 1, "rh");
        job.initialize(List.of("u1"));
        job.markDispatched();
        assertTrue(job.record(ImageResult.ok("j", "u1", "first", "w1")));
        assertFalse(job.record(ImageResult.ok("j", "u1", "second", "w2")));   // SQS at-least-once duplicate
        assertFalse(job.record(ImageResult.ok("j", "unknown", "x", "w")));
        assertEquals("first", job.toSummary(k -> "").entries().get(0).text());
        assertTrue(job.startCompleting());
        assertFalse(job.startCompleting());
    }

    @Test
    void notCompleteBeforeAllTasksWereDispatched() {
        Job job = new Job("j", "in", "reply", 1, "rh");
        job.initialize(List.of("u1"));
        job.record(ImageResult.ok("j", "u1", "t", "w"));
        assertFalse(job.isComplete());
        job.markDispatched();
        assertTrue(job.isComplete());
    }

    @Test
    void emptyInputCompletesImmediately() {
        Job job = new Job("j", "in", "reply", 1, "rh");
        job.initialize(List.of());
        job.markDispatched();
        assertTrue(job.isComplete());
        assertEquals(0, job.toSummary(k -> "").entries().size());
    }

    @Test
    void resumedJobOnlyQueuesImagesThatAreNotDoneYet() {
        // a previous manager died after 2 of the 4 distinct images were done; their results are on S3
        Job job = new Job("j", "in", "reply", 1, "rh");
        job.initialize(List.of("u1", "u2", "u1", "u3", "u4"));
        assertTrue(job.record(ImageResult.ok("j", "u3", "saved text", "old-worker")));
        assertTrue(job.record(ImageResult.failed("j", "u1", "HTTP 404 Not Found", "old-worker")));
        assertFalse(job.record(ImageResult.ok("j", "not-in-this-job", "x", "w")));
        assertEquals(List.of("u2", "u4"), job.pendingUrls());   // input order, saved ones skipped
        assertEquals(2, job.requiredWorkers());

        job.markDispatched();
        job.record(ImageResult.ok("j", "u2", "two", "w"));
        job.record(ImageResult.ok("j", "u4", "four", "w"));
        assertTrue(job.isComplete());
        Summary s = job.toSummary(k -> "");
        assertEquals("HTTP 404 Not Found", s.entries().get(2).error());
        assertEquals("saved text", s.entries().get(3).text());
    }

    @Test
    void jobWhoseImagesWereAllSavedCompletesWithoutWorkers() {
        Job job = new Job("j", "in", "reply", 3, "rh");
        job.initialize(List.of("u1", "u2"));
        job.record(ImageResult.ok("j", "u1", "a", "w"));
        job.record(ImageResult.ok("j", "u2", "b", "w"));
        assertEquals(List.of(), job.pendingUrls());
        assertEquals(0, job.requiredWorkers());
        job.markDispatched();
        assertTrue(job.isComplete());
    }

    @Test
    void requiredWorkersIsOnePerNOutstandingImages() {
        Job job = new Job("j", "in", "reply", 5, "rh");
        assertEquals(0, job.requiredWorkers()); // not initialized yet
        job.initialize(List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11"));
        assertEquals(3, job.requiredWorkers()); // ceil(11 / 5)
        for (int i = 1; i <= 7; i++) job.record(ImageResult.ok("j", String.valueOf(i), "", "w"));
        assertEquals(1, job.requiredWorkers()); // 4 left
    }
}
