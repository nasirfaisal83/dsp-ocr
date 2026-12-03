package dsp.ocr.manager;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkerScalerTest {

    @Test
    void startsMMinusKWorkers() {
        assertEquals(3, WorkerScaler.toLaunch(3, 0, 1, 19));   // no workers: one per n files
        assertEquals(2, WorkerScaler.toLaunch(5, 3, 4, 19));   // k=3 running, m=5 -> 2 more
        assertEquals(0, WorkerScaler.toLaunch(2, 3, 4, 19));   // enough workers already
    }

    @Test
    void neverExceedsTheInstanceLimit() {
        assertEquals(18, WorkerScaler.toLaunch(24, 0, 1, 19)); // manager + 18 workers = 19
        assertEquals(1, WorkerScaler.toLaunch(10, 2, 18, 19));
        assertEquals(0, WorkerScaler.toLaunch(10, 2, 19, 19));
        assertEquals(0, WorkerScaler.toLaunch(10, 2, 25, 19));
    }

    @Test
    void defaultLimitFitsTheLab() {
        // 10 distinct images with n=1 want 10 workers; with the default cap of 9 we run manager + 8
        assertEquals(8, WorkerScaler.toLaunch(10, 0, 1, dsp.ocr.common.Config.DEFAULT_INSTANCE_LIMIT));
    }

    @Test
    void requiredWorkersSumsOverConcurrentJobs() {
        Job a = new Job("a", "in", "r", 2, "rh");
        a.initialize(List.of("1", "2", "3"));           // ceil(3/2) = 2
        Job b = new Job("b", "in", "r", 10, "rh");
        b.initialize(List.of("x", "y"));                // ceil(2/10) = 1
        assertEquals(3, WorkerScaler.requiredWorkers(List.of(a, b)));
    }
}
