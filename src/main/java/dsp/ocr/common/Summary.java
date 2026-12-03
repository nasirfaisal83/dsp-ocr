package dsp.ocr.common;

import java.util.List;

/**
 * The summary file the manager uploads to S3 for one client: one entry per line of the input file,
 * in the original order. Either {@code text} (possibly empty) or {@code error} is set.
 */
public record Summary(String jobId, List<Entry> entries) {

    public record Entry(String url, String text, String error) {
        public boolean failed() { return error != null; }
    }
}
