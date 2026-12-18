package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;

import io.github.sandman92.videoobjecttracking.Standing.At;
import io.github.sandman92.videoobjecttracking.Standing.Does;
import org.junit.Test;

/**
 * What each run of a job does wherever its worker takes the lock, for runs 1 to 4 and every
 * later run that can have started meanwhile. Run 4 is the start WorkManager makes after it has
 * stopped the last run allowed.
 */
public class StandingTest {

    private static final int LAST = TrackWorker.MAX_ATTEMPTS;
    private static final At[] AFTER_START = { At.BEGIN, At.STOPPED, At.FINISHED };

    /** Nothing but the place, the run and the latest run started: no end, no path, access kept, not stopped. */
    private static Does plain(At at, int run, int latest) {
        return Standing.of(at, run, latest, false, false, false, false);
    }

    @Test
    public void aJobThatHasEndedIsLeftAloneEverywhere() {
        for (At at : At.values()) {
            for (int run = 1; run <= LAST + 1; run++) {
                for (int latest = 0; latest <= LAST + 1; latest++) {
                    for (int flags = 0; flags < 8; flags++) {
                        Does does = Standing.of(at, run, latest, true, (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0);
                        assertEquals(at + " run " + run + " latest " + latest, Does.NOTHING_ENDED, does);
                    }
                }
            }
        }
    }

    @Test
    public void aRunALaterOneHasReplacedDoesNothingWhereverItReturns() {
        for (At at : At.values()) {
            for (int run = 1; run <= LAST; run++) {
                for (int latest = run + 1; latest <= LAST + 1; latest++) {
                    // Stopped or not, its video refused or not.
                    for (int flags = 0; flags < 4; flags++) {
                        Does does = Standing.of(at, run, latest, false, false, (flags & 1) != 0, (flags & 2) != 0);
                        assertEquals(at + " run " + run + " latest " + latest, Does.NOTHING_REPLACED, does);
                    }
                }
            }
        }
    }

    @Test
    public void aRunThatReachesItsStartAfterALaterOneDoesNothing() {
        // Stopped before its worker reached the job. The later run has kept a path, or has not.
        for (int run = 1; run <= LAST; run++) {
            assertEquals(Does.NOTHING_REPLACED, Standing.of(At.START, run, run + 1, false, true, false, true));
            assertEquals(Does.NOTHING_REPLACED, Standing.of(At.START, run, run + 1, false, false, false, true));
        }
    }

    @Test
    public void aRunAfterItsStartDoesNothingOnceNoRunSpeaksForTheJob() {
        // The job ended and its end could not be written to a file.
        for (At at : AFTER_START) {
            for (int run = 1; run <= LAST + 1; run++) {
                assertEquals(at + " run " + run, Does.NOTHING_REPLACED, Standing.of(at, run, 0, false, false, true, true));
            }
        }
    }

    @Test
    public void aStartFindsAPathKeptByAStoppedRun() {
        for (int run = 2; run <= LAST + 1; run++) {
            assertEquals(Does.NOTHING_DONE, Standing.of(At.START, run, run - 1, false, true, false, false));
            // After the process ended, nothing says which run kept it.
            assertEquals(Does.NOTHING_DONE, Standing.of(At.START, run, 0, false, true, false, false));
        }
    }

    @Test
    public void aStartGoesOnForEachRunAllowed() {
        for (int run = 1; run <= LAST; run++) {
            for (int latest = 0; latest < run; latest++) {
                assertEquals("run " + run + " latest " + latest, Does.GO, plain(At.START, run, latest));
            }
        }
    }

    @Test
    public void theStartAfterTheLastRunAllowedFailsTheJobThatRunLeftOpen() {
        // Run 3 started in this process, was stopped, and has not ended the job: at the provider, at a frame, or with its path in hand.
        assertEquals(Does.FAIL_STOPPED, plain(At.START, LAST + 1, LAST));
        assertEquals(Does.FAIL_STOPPED, Standing.of(At.START, LAST + 1, LAST, false, false, false, true));
    }

    @Test
    public void theStartAfterTheLastRunAllowedFailsTheJobWhenThatRunNeverReachedIt() {
        // Run 3 was stopped before its worker reached the job. This process saw run 1 or 2 stopped.
        for (int latest = 1; latest < LAST; latest++) assertEquals(Does.FAIL_STOPPED, plain(At.START, LAST + 1, latest));
    }

    @Test
    public void theStartAfterTheLastRunAllowedTracksWhenTheEarlierRunsEndedWithTheirProcess() {
        assertEquals(Does.GO, plain(At.START, LAST + 1, 0));
    }

    @Test
    public void theLatestRunBeginsWhenTheProviderHasAnswered() {
        for (int run = 1; run <= LAST + 1; run++) assertEquals(Does.GO, plain(At.BEGIN, run, run));
    }

    @Test
    public void theLatestRunDropsAJobWhoseVideoIsRefusedStoppedOrNot() {
        for (int run = 1; run <= LAST + 1; run++) {
            assertEquals(Does.DROP, Standing.of(At.BEGIN, run, run, false, false, true, false));
            assertEquals(Does.DROP, Standing.of(At.BEGIN, run, run, false, false, true, true));
        }
    }

    @Test
    public void theLatestRunStoppedBeforeItBeginsEndsAsOneStoppedAtAFrame() {
        for (At at : new At[] { At.BEGIN, At.STOPPED }) {
            for (int run = 1; run <= LAST + 1; run++) {
                Does does = Standing.of(at, run, run, false, false, false, true);
                assertEquals(at + " run " + run, run < LAST ? Does.QUEUE : Does.FAIL_STOPPED, does);
            }
        }
    }

    @Test
    public void theLatestRunRecordsWhatItsTrackReturnedEvenOnceStopped() {
        for (int run = 1; run <= LAST + 1; run++) {
            assertEquals(Does.GO, plain(At.FINISHED, run, run));
            assertEquals(Does.GO, Standing.of(At.FINISHED, run, run, false, false, false, true));
        }
    }
}
