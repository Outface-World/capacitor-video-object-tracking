package io.github.sandman92.videoobjecttracking;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * How a job's worker reaches the plugin in the same process: its progress and rows on the way
 * out, a request to stop on the way in. A worker the system runs with no plugin loaded (the app
 * has no WebView yet) sends to nobody; the finished path holds every row either way.
 * {@code docs/how-it-works.md} → "Jobs on Android".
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
    private static final Set<String> stops = ConcurrentHashMap.newKeySet();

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

    /** The job's worker is this far along. Dropped once the job was ended from outside. */
    static void running(String id, double progress) {
        synchronized (ORDER) {
            if (!stops.contains(id)) progress(id, "running", progress, null);
        }
    }

    /** A batch of rows from the job's worker. Dropped once the job was ended from outside. */
    static void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
        synchronized (ORDER) {
            Sink to = sink.get();
            if (to != null && !stops.contains(id)) to.rows(id, run, forward, rowsJson, reachedMs);
        }
    }

    /**
     * The job was ended from outside its worker, with {@code state} as its last event. Its
     * worker, if it is running, stops at its next frame and sends nothing more.
     */
    static void end(String id, String state, String failureJson) {
        synchronized (ORDER) {
            stops.add(id);
            progress(id, state, 0, failureJson);
        }
    }

    static boolean stopAsked(String id) {
        return stops.contains(id);
    }

    /** The job's worker has stopped, or found the job ended when its turn came. */
    static void stopped(String id) {
        stops.remove(id);
    }
}
