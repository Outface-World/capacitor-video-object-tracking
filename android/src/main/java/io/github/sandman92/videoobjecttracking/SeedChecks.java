package io.github.sandman92.videoobjecttracking;

import java.util.HashSet;
import java.util.Set;

/**
 * The start-frame checks {@link VideoObjectTrackingPlugin} runs beside WorkManager: as soon as a
 * track is asked for, whether its start frame has anything to follow, so that answer never waits
 * for the job to be run or behind other tracks.
 *
 * <p>Nothing to follow is handed to {@link Outcomes}, which fails the job. Any other outcome
 * (followable, or the check couldn't read the video) is dropped, and the job reports it when it
 * runs. A check whose job is already running is skipped: the job checks its own start frame
 * first. A check that finishes after its job was cancelled leaves nothing behind. Plain Java, so
 * it runs under JUnit.
 */
final class SeedChecks {

    /** The check itself: returns if the start frame has something to follow, else throws. */
    interface Check {
        void run() throws Exception;
    }

    /** What the plugin does with a check's outcome. */
    interface Outcomes {
        /** The start frame has nothing to follow ({@code failure.point} -1 for the box): fail the job. */
        void nothingToFollow(String id, TrackRun.Failure failure);

        /** The check itself failed (left for the job to report): log it. */
        void checkFailed(String id, Exception error);
    }

    /** Whether a job has started, in which case it checks its own start frame. */
    interface Started {
        boolean started(String id) throws Exception;
    }

    private final Outcomes outcomes;
    /** The jobs whose check is still to answer. Guarded by itself. */
    private final Set<String> checking = new HashSet<>();

    SeedChecks(Outcomes outcomes) {
        this.outcomes = outcomes;
    }

    /** A track was asked for: its check is about to run. */
    void begin(String id) {
        synchronized (checking) {
            checking.add(id);
        }
    }

    /**
     * Run {@code check} for job {@code id} (on the caller's thread) and hand on what it says,
     * unless the job is gone or has started already.
     */
    void run(String id, Started started, Check check) {
        synchronized (checking) {
            if (!checking.contains(id)) return;
        }
        try {
            if (started.started(id)) {
                forget(id);
                return;
            }
        } catch (Exception error) {
            // Can't tell: check anyway.
            outcomes.checkFailed(id, error);
        }
        TrackRun.Failure nothing = null;
        try {
            check.run();
        } catch (TrackRun.Failure failure) {
            if (TrackRun.REASON_NOTHING.equals(failure.reason)) nothing = failure;
            else outcomes.checkFailed(id, failure);
        } catch (Exception error) {
            // Left for the job to find and report.
            outcomes.checkFailed(id, error);
        }
        synchronized (checking) {
            // Cancelled meanwhile: nobody is asking any more.
            if (!checking.remove(id)) return;
        }
        if (nothing != null) outcomes.nothingToFollow(id, nothing);
    }

    /** The job was cancelled: its check's answer is not wanted. */
    void forget(String id) {
        synchronized (checking) {
            checking.remove(id);
        }
    }

    /** How many checks are still to answer. */
    int size() {
        synchronized (checking) {
            return checking.size();
        }
    }
}
