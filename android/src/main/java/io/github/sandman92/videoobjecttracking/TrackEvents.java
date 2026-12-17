package io.github.sandman92.videoobjecttracking;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How a job's worker reaches the plugin in the same process: its progress and rows on the way
 * out, a request to stop on the way in. A worker the system runs with no plugin loaded (the app
 * has no WebView yet) sends to nobody; the finished path holds every row either way.
 */
final class TrackEvents {

    interface Sink {
        /** {@code failureJson}: the API's {@code TrackFailure}, or null. */
        void progress(String id, String state, double progress, String failureJson);

        /** {@code rowsJson}: a JSON array of the API's {@code TrackRow}. */
        void rows(String id, int run, boolean forward, String rowsJson, double reachedMs);
    }

    private static volatile Sink sink;
    private static final Set<String> stops = ConcurrentHashMap.newKeySet();

    private TrackEvents() {}

    static void listen(Sink to) {
        sink = to;
    }

    static void progress(String id, String state, double progress, String failureJson) {
        Sink to = sink;
        if (to != null) to.progress(id, state, progress, failureJson);
    }

    static void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
        Sink to = sink;
        if (to != null) to.rows(id, run, forward, rowsJson, reachedMs);
    }

    /** Ask the job's worker, if it is running, to stop at its next frame. */
    static void stop(String id) {
        stops.add(id);
    }

    static boolean stopAsked(String id) {
        return stops.contains(id);
    }

    static void stopped(String id) {
        stops.remove(id);
    }
}
