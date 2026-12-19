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
        public void progress(String id, String state, double progress, String failureJson, String findAgainJson) {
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
        TrackEvents.end(A, "cancelled", 0, null);
        TrackEvents.end(B, "cancelled", 0, null);
    }

    @Test
    public void nothingOfAJobFollowsItsEndFromOutside() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.started(A, 1);
        TrackEvents.running(A, 1, 0);
        TrackEvents.running(A, 1, 0.1);
        TrackEvents.rows(A, 1, true, "[]", 100);
        TrackEvents.end(A, "cancelled", 0, null);
        assertFalse(TrackEvents.speaks(A, 1));
        // The worker has not reached its next frame yet.
        TrackEvents.running(A, 1, 0.2);
        TrackEvents.rows(A, 1, true, "[]", 200);
        assertEquals(Arrays.asList(A + " running", A + " running", A + " rows", A + " cancelled"), seen.events);
    }

    @Test
    public void anotherJobIsStillHeard() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.started(B, 1);
        TrackEvents.running(B, 1, 0);
        TrackEvents.end(A, "failed", 0, "{}");
        TrackEvents.running(B, 1, 0.5);
        TrackEvents.rows(B, 1, false, "[]", 0);
        assertEquals(Arrays.asList(B + " running", A + " failed", B + " running", B + " rows"), seen.events);
    }

    @Test
    public void aRunTheNextHasReplacedSendsNothing() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.started(A, 1);
        TrackEvents.running(A, 1, 0);
        // The system stopped run 1, and run 2 starts before run 1 has returned.
        TrackEvents.started(A, 2);
        assertFalse(TrackEvents.speaks(A, 1));
        assertTrue(TrackEvents.speaks(A, 2));
        TrackEvents.running(A, 1, 0.4);
        TrackEvents.rows(A, 1, true, "[]", 100);
        TrackEvents.running(A, 2, 0);
        TrackEvents.rows(A, 2, true, "[]", 50);
        assertEquals(Arrays.asList(A + " running", A + " running", A + " rows"), seen.events);
    }

    @Test
    public void aRunThatStartsAfterALaterOneNeverSpeaks() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        // Run 1 was stopped before its worker reached the job, and reaches it after run 2 has.
        TrackEvents.started(A, 2);
        TrackEvents.started(A, 1);
        assertEquals(2, TrackEvents.speaker(A));
        assertFalse(TrackEvents.speaks(A, 1));
        TrackEvents.running(A, 1, 0);
        TrackEvents.rows(A, 1, true, "[]", 100);
        assertTrue(seen.events.isEmpty());
    }

    @Test
    public void aStoppedRunIsTheLatestUntilTheNextStarts() {
        TrackEvents.started(A, 2);
        // Run 2 was stopped and said so. Run 1 returns before run 3 starts, and is still not the latest.
        assertEquals(2, TrackEvents.speaker(A));
        assertFalse(TrackEvents.speaks(A, 1));
        TrackEvents.started(A, 3);
        assertEquals(3, TrackEvents.speaker(A));
        assertFalse(TrackEvents.speaks(A, 2));
    }

    @Test
    public void aJobThatEndedHasNoSpeakerWhicheverRunEndedIt() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.started(A, 3);
        TrackEvents.running(A, 3, 0);
        // The fourth start finds that run 3 started and ends the job in its place.
        TrackEvents.end(A, "failed", 0.2, "{}");
        TrackEvents.running(A, 3, 0.3);
        TrackEvents.rows(A, 3, true, "[]", 100);
        assertEquals(0, TrackEvents.speaker(A));
        assertFalse(TrackEvents.speaks(A, 3));
        assertEquals(Arrays.asList(A + " running", A + " failed"), seen.events);
    }

    @Test
    public void aPluginDestroyedAfterItsSuccessorLoadedLeavesTheSuccessorListening() {
        Seen old = new Seen();
        Seen successor = new Seen();
        TrackEvents.listen(old);
        TrackEvents.listen(successor);
        TrackEvents.unlisten(old);
        TrackEvents.progress(A, "running", 0.5, null);
        assertEquals(Arrays.asList(A + " running"), successor.events);
        assertTrue(old.events.isEmpty());
    }

    @Test
    public void theListeningPluginDestroyedLeavesNobodyListening() {
        Seen seen = new Seen();
        TrackEvents.listen(seen);
        TrackEvents.unlisten(seen);
        TrackEvents.progress(A, "running", 0.5, null);
        assertTrue(seen.events.isEmpty());
    }
}
