package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Which tracks run as a foreground service: past the footage limit, or finding again on the sphere. */
public class ForegroundTest {

    private static final double AFTER = 60;

    @Test
    public void aTrackUnderTheLimitStaysOrdinaryWorkUnlessItFindsAgainOnTheSphere() {
        assertFalse(TrackWorker.inForeground(8, AFTER, false));
        assertFalse(TrackWorker.inForeground(AFTER, AFTER, false));
        assertTrue(TrackWorker.inForeground(8, AFTER, true));
        assertTrue(TrackWorker.inForeground(0, AFTER, true));
    }

    @Test
    public void aTrackOverTheLimitRunsInTheForegroundEitherWay() {
        assertTrue(TrackWorker.inForeground(AFTER + 0.1, AFTER, false));
        assertTrue(TrackWorker.inForeground(AFTER + 0.1, AFTER, true));
    }
}
