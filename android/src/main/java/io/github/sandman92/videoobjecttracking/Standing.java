package io.github.sandman92.videoobjecttracking;

/**
 * What a run of a job does at each point where its worker holds {@link TrackEvents#ORDER}: a
 * worker the system stopped returns late, and WorkManager may have started the next run by
 * then. Plain Java, so it runs under JUnit. {@code docs/how-it-works.md} → "Jobs on Android".
 */
final class Standing {

    /** Where the worker is. */
    enum At {
        /** Its turn came: it has asked nothing and sent nothing. */
        START,
        /** The provider has answered: it is about to track. */
        BEGIN,
        /** The track was stopped at a frame. */
        STOPPED,
        /** The track returned a whole path, or failed. */
        FINISHED
    }

    enum Does {
        /** The job has ended with no path: record nothing, send nothing, return. */
        NOTHING_ENDED,
        /** A later run has started: record nothing, send nothing, return. */
        NOTHING_REPLACED,
        /** The job's path is kept: return. */
        NOTHING_DONE,
        /** Record the job as failed: the system stopped the last run allowed. */
        FAIL_STOPPED,
        /** Record the job as dropped: the app's access to its video has ended. */
        DROP,
        /** Send {@code queued} and return: WorkManager starts the next run. */
        QUEUE,
        /** Go on: start, track, or record what the track returned. */
        GO
    }

    private Standing() {}

    /**
     * {@code latest} is {@link TrackEvents#speaker}: the latest run to start in this process, 0
     * once the job has ended. {@code accessEnded} and {@code stopped} are read at {@link At#BEGIN}.
     */
    static Does of(At at, int run, int latest, boolean ended, boolean hasPath, boolean accessEnded, boolean stopped) {
        if (ended) return Does.NOTHING_ENDED;
        if (at == At.START) {
            if (latest > run) return Does.NOTHING_REPLACED;
            // Kept by a run the system stopped as it ended: WorkManager dropped that run's result.
            if (hasPath) return Does.NOTHING_DONE;
            // Past the last run allowed, in a process that saw an earlier one: each was stopped, and none has ended the job.
            if (run > TrackWorker.MAX_ATTEMPTS && latest > 0) return Does.FAIL_STOPPED;
            return Does.GO;
        }
        // Also once the job has ended with no file to say so.
        if (latest != run) return Does.NOTHING_REPLACED;
        if (at == At.FINISHED) return Does.GO;
        if (at == At.BEGIN && accessEnded) return Does.DROP;
        if (at == At.STOPPED || stopped) return run >= TrackWorker.MAX_ATTEMPTS ? Does.FAIL_STOPPED : Does.QUEUE;
        return Does.GO;
    }
}
