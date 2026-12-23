package io.github.sandman92.videoobjecttracking;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * How a job's worker reaches the plugin in the same process: its progress and rows on the way
 * out, a request to stop on the way in. A worker the system runs with no plugin loaded sends to
 * nobody; the finished path holds every row. {@code docs/how-it-works.md} → "Jobs on Android".
 */
final class TrackEvents {

    interface Sink {
        /** {@code failureJson}: the API's {@code TrackFailure}, or null. {@code findAgainJson}: the API's {@code FindAgainState}, or null. */
        void progress(String id, String state, double progress, String failureJson, String findAgainJson);

        /** {@code rowsJson}: a JSON array of the API's {@code TrackRow}. */
        void rows(String id, int run, boolean forward, String rowsJson, double reachedMs);
    }

    /**
     * Held to end a job and to send any event of one: a job's last event is sent with its end
     * recorded, and nothing of the job is sent after it.
     */
    static final Object ORDER = new Object();

    /** Names this process. A job that carries another name has outlived the process that took its request. */
    static final String PROCESS = UUID.randomUUID().toString();

    /** Set and cleared on the main thread, which never waits for {@link #ORDER}. */
    private static final AtomicReference<Sink> sink = new AtomicReference<>();

    /**
     * The run that speaks for each job: the latest one to start in this process, until the job
     * ends. WorkManager can start a run before the one it stopped has returned.
     */
    private static final Map<String, Integer> speaking = new ConcurrentHashMap<>();

    private TrackEvents() {}

    static void listen(Sink to) {
        sink.set(to);
    }

    /** Stop sending to {@code from}. Nothing if another sink listens by now: the events are that one's. */
    static void unlisten(Sink from) {
        sink.compareAndSet(from, null);
    }

    /** A job's state. A caller that ends the job holds {@link #ORDER} from its check to this call. */
    static void progress(String id, String state, double progress, String failureJson) {
        synchronized (ORDER) {
            Sink to = sink.get();
            if (to != null) to.progress(id, state, progress, failureJson, null);
        }
    }

    /**
     * Run {@code run} of the job has started. It speaks for the job from here and every earlier
     * run goes silent. A run that starts after a later one never speaks: the number only rises.
     */
    static void started(String id, int run) {
        speaking.merge(id, run, Math::max);
    }

    /** The run that speaks for the job, or 0 when none does. */
    static int speaker(String id) {
        Integer run = speaking.get(id);
        return run == null ? 0 : run;
    }

    /** Whether run {@code run} speaks for the job. A run that does not stops at its next frame, records nothing and sends nothing. */
    static boolean speaks(String id, int run) {
        return speaker(id) == run;
    }

    /** Run {@code run} is this far along. Dropped unless it speaks for the job. */
    static void running(String id, int run, double progress) {
        running(id, run, progress, null);
    }

    /** The same, with the API's {@code FindAgainState} for a job that finds again. */
    static void running(String id, int run, double progress, String findAgainJson) {
        synchronized (ORDER) {
            Sink to = sink.get();
            if (to != null && speaks(id, run)) to.progress(id, "running", progress, null, findAgainJson);
        }
    }

    /** A batch of rows from run {@code run}. Dropped unless it speaks for the job. */
    static void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
        synchronized (ORDER) {
            Sink to = sink.get();
            if (to != null && speaks(id, run)) to.rows(id, run, forward, rowsJson, reachedMs);
        }
    }

    /** The job has ended, with {@code state} as its last event: no run speaks for it from here, and it holds no model. */
    static void end(String id, String state, double progress, String failureJson) {
        synchronized (ORDER) {
            speaking.remove(id);
            Models.release(id);
            progress(id, state, progress, failureJson);
        }
    }
}
