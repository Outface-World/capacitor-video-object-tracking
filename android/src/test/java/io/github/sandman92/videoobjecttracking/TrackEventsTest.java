package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Test;

/** What reaches the plugin from a job's worker, and what is dropped. */
public class TrackEventsTest {

    private static final String A = "6f1c0a2e-3d6b-4f0e-9a51-0c9d6f3a7b11";
    private static final String B = "0b7e5c9a-1f22-4c3d-8e44-5a6b7c8d9e0f";

    private static final class Seen implements TrackEvents.Sink {

        final List<String> events = new ArrayList<>();

        @Override
        public void progress(String id, String state, double progress, String failureJson) {
            events.add(id + " " + state);
        }

        @Override
        public void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
            events.add(id + " rows");
        }
    }

    @After
    public void forget() {
        TrackEvents.listen(null);
        TrackEvents.stopped(A);
        TrackEvents.stopped(B);
    }

    @Test
    public void nothingOfAJobFollowsItsEndFromOutside() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.running(A, 0.1);
        TrackEvents.rows(A, 1, true, "[]", 100);
        TrackEvents.end(A, "cancelled", null);
        assertTrue(TrackEvents.stopAsked(A));
        // The worker has not reached its next frame yet.
        TrackEvents.running(A, 0.2);
        TrackEvents.rows(A, 1, true, "[]", 200);
        assertEquals(Arrays.asList(A + " running", A + " rows", A + " cancelled"), seen.events);
    }

    @Test
    public void anotherJobIsStillHeard() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.end(A, "failed", "{}");
        TrackEvents.running(B, 0.5);
        TrackEvents.rows(B, 1, false, "[]", 0);
        assertEquals(Arrays.asList(A + " failed", B + " running", B + " rows"), seen.events);
    }

    @Test
    public void aWorkerThatHasStoppedIsForgotten() {
        TrackEvents.end(A, "cancelled", null);
        TrackEvents.stopped(A);
        assertFalse(TrackEvents.stopAsked(A));
    }

    @Test
    public void aPluginDestroyedAfterItsSuccessorLoadedLeavesTheSuccessorListening() {
        Seen old = new Seen();
        Seen successor = new Seen();
        TrackEvents.listen(old);
        TrackEvents.listen(successor);
        TrackEvents.unlisten(old);
        TrackEvents.running(A, 0.5);
        assertEquals(Arrays.asList(A + " running"), successor.events);
        assertTrue(old.events.isEmpty());
    }

    @Test
    public void theListeningPluginDestroyedLeavesNobodyListening() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.unlisten(seen);
        TrackEvents.running(A, 0.5);
        assertTrue(seen.events.isEmpty());
    }
}
