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
        /** {@code failureJson}: the API's {@code TrackFailure}, or null. */
        void progress(String id, String state, double progress, String failureJson);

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
     * The run that speaks for each job: the latest one started, until it is over or the job
     * ends. WorkManager can start a run while the one it stopped is still at a frame.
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
            if (to != null) to.progress(id, state, progress, failureJson);
        }
    }

    /** Run {@code run} of the job starts and speaks for it from here. An earlier run still at a frame goes silent. */
    static void begin(String id, int run) {
        synchronized (ORDER) {
            speaking.put(id, run);
            progress(id, "running", 0, null);
        }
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
        synchronized (ORDER) {
            if (speaks(id, run)) progress(id, "running", progress, null);
        }
    }

    /** A batch of rows from run {@code run}. Dropped unless it speaks for the job. */
    static void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
        synchronized (ORDER) {
            Sink to = sink.get();
            if (to != null && speaks(id, run)) to.rows(id, run, forward, rowsJson, reachedMs);
        }
    }

    /** The job has ended, with {@code state} as its last event: no run speaks for it from here. */
    static void end(String id, String state, double progress, String failureJson) {
        synchronized (ORDER) {
            speaking.remove(id);
            progress(id, state, progress, failureJson);
        }
    }

    /** Run {@code run} is over and the job is not: the system stopped it, or it found the job ended. */
    static void over(String id, int run) {
        speaking.remove(id, run);
    }
}
