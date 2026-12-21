package io.github.sandman92.videoobjecttracking;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * One track: forwards from the start frame to the end of the range, then backwards to its
 * beginning. Hands its rows to the listener in batches and returns the whole path.
 * {@code docs/how-it-works.md} → "A run".
 */
final class TrackRun {

    /** At most 30 tracked frames a second (a 60 fps clip is tracked on every other frame). */
    static final long MIN_GAP_US = 30_000;
    /** Memory for one backwards piece of tracking frames. */
    static final long BUFFER_BYTES = 64L * 1024 * 1024;
    /** Footage in one backwards piece, at most: how far past a loss going back can read. */
    static final long PIECE_US = 2_000_000;
    /** Where to look for the start frame first: just before the start time. */
    private static final long SEED_WINDOW_US = 100_000;
    /** Then this far before it, for footage with gaps between frames. */
    private static final long SEED_LOOKBACK_US = 1_000_000;
    /** Rows handed to the listener at a time: a third of a second of video. */
    static final int BATCH = 10;

    static final String REASON_NOTHING = "nothing-to-follow";
    static final String REASON_UNREADABLE = "unreadable-video";
    static final String REASON_FAILED = "failed";

    /** Why there is no path: one of the reasons above, and for a point, which. */
    static final class Failure extends Exception {

        final String reason;
        /** -1 for the box, or when no one point is to blame. */
        final int point;

        Failure(String reason, int point, String message) {
            super(message);
            this.reason = reason;
            this.point = point;
        }
    }

    /** Stopped from outside (cancelled, or the system stopped the job). */
    static final class Stopped extends Exception {}

    interface Listener {
        boolean stopped();

        /** 0–1. */
        void progress(double done);

        /** Once the range is known: how many seconds of footage will be tracked. */
        default void started(double seconds) {}

        /**
         * The next rows of one side, in the order they were tracked: forwards in time order with
         * the start frame's row first, backwards latest first.
         */
        default void rows(boolean forward, List<TrackRow> batch) {}

        /** With find-again, for a drawn box: the label the start frame's detections give it. */
        default void label(String label) {}

        /** Find-again is off for the rest of the track, and why. */
        default void findAgainOff(String reason, String message) {}
    }

    /** What finds the subject again, and how. */
    static final class FindAgainSettings {

        final FindAgain.Detector detector;
        /** Null for a drawn box: the start frame gives it. */
        final String label;
        final float threshold;
        final long maxGapUs;

        FindAgainSettings(FindAgain.Detector detector, String label, float threshold, long maxGapUs) {
            this.detector = detector;
            this.label = label;
            this.threshold = threshold;
            this.maxGapUs = maxGapUs;
        }
    }

    private final FrameReader.Opener source;
    private final float[] coords;
    private final boolean isBox;
    /** The video is equirectangular: the subject is followed over its sphere. */
    private final boolean sphere;
    private final long seedUs;
    private final long requestedStartUs;
    private final long requestedEndUs;
    private final long bufferBytes;
    /** Null for a track without find-again. */
    private FindAgainSettings findAgain;

    /** For the log: what was tracked. */
    int width;
    int height;
    long seedPts;
    long startUs;
    long endUs;
    /** How long each direction took, decoding included, milliseconds. */
    long forwardMs;
    long backMs;
    /** The earliest frame read going back (the decoder's run-up aside), microseconds; the start frame's if none. */
    long earliestReadUs;

    /**
     * {@code coords}: {@code [x, y, width, height]} for a box, {@code [x0, y0, …]} for up to
     * three points, normalised to the frame as shown. {@code seedUs}: the start time.
     */
    TrackRun(FrameReader.Opener source, float[] coords, boolean isBox, long seedUs, long startUs, long endUs, long bufferBytes) {
        this(source, coords, isBox, false, seedUs, startUs, endUs, bufferBytes);
    }

    /** {@code sphere}: the video is equirectangular, and {@code coords} are fractions of its frame. */
    TrackRun(
        FrameReader.Opener source,
        float[] coords,
        boolean isBox,
        boolean sphere,
        long seedUs,
        long startUs,
        long endUs,
        long bufferBytes
    ) {
        this.source = source;
        this.coords = coords;
        this.isBox = isBox;
        this.sphere = sphere;
        this.seedUs = seedUs;
        this.requestedStartUs = startUs;
        this.requestedEndUs = endUs;
        this.bufferBytes = bufferBytes;
    }

    /** Find the subject again after it is lost. Only for a box on a flat video. */
    TrackRun findAgain(FindAgainSettings settings) {
        findAgain = isBox && !sphere ? settings : null;
        return this;
    }

    TrackPath run(Listener listener) throws Failure, Stopped, IOException, InterruptedException {
        try (FrameReader frames = source.open()) {
            return run(frames, listener);
        } catch (FrameReader.Unreadable error) {
            throw new Failure(REASON_UNREADABLE, -1, "The device cannot read this file as video: " + error.getMessage());
        }
    }

    /** The same, from frames already open. */
    TrackPath run(FrameReader frames, Listener listener) throws Failure, Stopped, IOException, InterruptedException {
        range(frames);
        listener.started((endUs - startUs) / 1e6);

        LumaFrame seedFrame = seedFrame(frames);
        if (listener.stopped()) throw new Stopped();
        Follower fwd = followable(seedFrame);
        FindAgain find =
            findAgain == null
                ? null
                : new FindAgain(findAgain.detector, findAgain.label, findAgain.threshold, findAgain.maxGapUs, wire(listener));
        if (find != null) find.start(seedFrame, coords);
        if (listener.stopped()) throw new Stopped();
        TrackPath path = new TrackPath(seedPts);
        double total = Math.max(1, seedPts - startUs + (endUs - seedPts));

        // Forwards, streamed, thinned from the start frame.
        long began = System.currentTimeMillis();
        Batcher forward = new Batcher(true, path, listener);
        forward.add(fwd.row(seedPts));
        TrackSide ahead = new TrackSide(fwd, seedPts, find, this::boxFollower);
        if (endUs >= seedPts + MIN_GAP_US) {
            frames.decode(seedPts + MIN_GAP_US, endUs, MIN_GAP_US, (frame) -> {
                TrackRow row = ahead.step(frame);
                if (row != null) forward.add(row);
                listener.progress((frame.timeUs - seedPts) / total);
                return ahead.goesOn() && !listener.stopped();
            });
        }
        if (listener.stopped()) throw new Stopped();
        forward.flush();
        forwardMs = System.currentTimeMillis() - began;
        double forwardShare = (endUs - seedPts) / total;
        listener.progress(forwardShare);

        // Backwards, a piece at a time, each walked in reverse. Samples are
        // counted from the start frame: each at least MIN_GAP_US before the last.
        long backBegan = System.currentTimeMillis();
        TrackSide back = new TrackSide(follower(seedFrame), seedPts, find, this::boxFollower);
        Batcher backward = new Batcher(false, path, listener);
        long frameBytes = Math.max(1, seedFrame.bytes());
        int fits = (int) Math.max(2, Math.min(Integer.MAX_VALUE, bufferBytes / frameBytes));
        // Assuming 30 frames a second until a piece shows otherwise.
        long pieceUs = Math.max(MIN_GAP_US, Math.min(PIECE_US, fits * MIN_GAP_US));
        long kept = seedPts;
        long pieceEnd = seedPts - 1;
        earliestReadUs = seedPts;
        List<LumaFrame> before = new ArrayList<>();
        while (back.goesOn() && pieceEnd >= startUs) {
            long pieceStart = Math.max(startUs, pieceEnd - pieceUs + 1);
            before.clear();
            if (!readPiece(frames, pieceStart, pieceEnd, fits, before, listener)) {
                // More frames than fit: shorter pieces, from what this one showed of the frame rate.
                long span = before.get(before.size() - 1).timeUs - before.get(0).timeUs;
                long shorter = Math.max(1, (((span * (fits - 1)) / Math.max(1, before.size() - 1)) * 9) / 10);
                pieceUs = Math.min(pieceUs - 1, shorter);
                if (pieceUs < 1) throw new IOException("frames too dense to read back");
                continue;
            }
            if (!before.isEmpty()) earliestReadUs = Math.min(earliestReadUs, before.get(0).timeUs);
            for (int i = before.size() - 1; i >= 0 && back.goesOn(); i--) {
                LumaFrame frame = before.get(i);
                if (kept - frame.timeUs < MIN_GAP_US) continue;
                kept = frame.timeUs;
                TrackRow row = back.step(frame);
                if (row != null) backward.add(row);
                listener.progress(forwardShare + (seedPts - frame.timeUs) / total);
                if (listener.stopped()) throw new Stopped();
            }
            pieceEnd = pieceStart - 1;
        }
        before.clear();
        backward.flush();
        backMs = System.currentTimeMillis() - backBegan;
        return path;
    }

    /** Find-again's events, passed on to the run's listener. */
    private static FindAgain.Listener wire(Listener listener) {
        return new FindAgain.Listener() {
            @Override
            public boolean stopped() {
                return listener.stopped();
            }

            @Override
            public void label(String label) {
                listener.label(label);
            }

            @Override
            public void off(String reason, String message) {
                listener.findAgainOff(reason, message);
            }
        };
    }

    /** Collects one side's rows into the path and hands them on {@link #BATCH} at a time. */
    private static final class Batcher {

        private final boolean isForward;
        private final TrackPath path;
        private final Listener listener;
        private List<TrackRow> batch = new ArrayList<>(BATCH);

        Batcher(boolean isForward, TrackPath path, Listener listener) {
            this.isForward = isForward;
            this.path = path;
            this.listener = listener;
        }

        void add(TrackRow row) {
            path.add(isForward, row);
            batch.add(row);
            // A lost row goes out at once: with find-again no row follows it until the subject is found.
            if (batch.size() >= BATCH || !row.anyTracked()) flush();
        }

        void flush() {
            if (batch.isEmpty()) return;
            listener.rows(isForward, batch);
            batch = new ArrayList<>(BATCH);
        }
    }

    /**
     * Only whether the start frame has anything to follow: the start frame is read and checked,
     * and nothing else. Returns normally if it has, and throws the {@link Failure} {@link #run}
     * would.
     */
    void check() throws Failure, IOException, InterruptedException {
        try (FrameReader frames = source.open()) {
            check(frames);
        } catch (FrameReader.Unreadable error) {
            throw new Failure(REASON_UNREADABLE, -1, error.getMessage());
        }
    }

    /** The same, from frames already open. */
    void check(FrameReader frames) throws Failure, IOException, InterruptedException {
        range(frames);
        followable(seedFrame(frames));
    }

    private void range(FrameReader frames) {
        endUs = requestedEndUs;
        if (frames.durationUs() > 0) endUs = Math.min(endUs, frames.durationUs());
        startUs = Math.max(0, Math.min(requestedStartUs, seedUs));
        endUs = Math.max(endUs, seedUs);
        width = frames.width();
        height = frames.height();
    }

    /**
     * The frame shown at the start time: the last at or before it, or, for a start time before
     * the first frame, the first one after. {@code docs/how-it-works.md} → "A run" has the order.
     */
    private LumaFrame seedFrame(FrameReader frames) throws Failure, IOException, InterruptedException {
        LumaFrame[] found = { null };
        long budgetUs = Math.max(SEED_LOOKBACK_US, (bufferBytes / Math.max(1, (long) width * height)) * MIN_GAP_US);
        for (long window : new long[] { SEED_WINDOW_US, SEED_LOOKBACK_US, budgetUs }) {
            frames.decode(Math.max(0, seedUs - window), seedUs, 0, (frame) -> {
                found[0] = frame;
                return true;
            });
            if (found[0] != null || seedUs - window <= 0) break;
        }
        if (found[0] == null) {
            frames.decode(seedUs, seedUs + SEED_LOOKBACK_US, 0, (frame) -> {
                found[0] = frame;
                return false;
            });
        }
        if (found[0] == null) {
            throw new Failure(REASON_UNREADABLE, -1, "The device cannot read this file as video: no frame at the start time");
        }
        seedPts = found[0].timeUs;
        return found[0];
    }

    /** A tracker on the start frame, if there is anything there to follow. */
    private Follower followable(LumaFrame seed) throws Failure {
        Follower tracker = follower(seed);
        int nothing = tracker.nothingToFollow();
        if (nothing == SubjectTracker.FOLLOWABLE) return tracker;
        if (nothing == SubjectTracker.THE_BOX) {
            throw new Failure(REASON_NOTHING, -1, "Nothing to follow in the box");
        }
        throw new Failure(REASON_NOTHING, nothing, "Nothing to follow under point " + (nothing + 1));
    }

    /**
     * Every frame from {@code from} to {@code to}, unthinned (thinning is
     * counted from the start frame, so it is done walking back). Returns false,
     * with what was read so far, if more than {@code fits} frames came.
     */
    private static boolean readPiece(FrameReader frames, long from, long to, int fits, List<LumaFrame> into, Listener listener)
        throws IOException, InterruptedException, Stopped
    {
        boolean[] full = { false };
        frames.decode(from, to, 0, (frame) -> {
            if (into.size() >= fits) {
                full[0] = true;
                return false;
            }
            into.add(frame);
            return !listener.stopped();
        });
        if (listener.stopped()) throw new Stopped();
        return !full[0];
    }

    /** A tracker on the start frame {@code seed}, for one side of the track. */
    private Follower follower(LumaFrame seed) {
        return follower(seed, coords, isBox);
    }

    /** A tracker on {@code frame} for {@code box}, normalised to the frame: where a side starts again once its subject is found. */
    private Follower boxFollower(LumaFrame frame, float[] box) {
        return follower(frame, box, true);
    }

    /** A tracker on {@code frame} from {@code coords}, normalised to the frame. */
    private Follower follower(LumaFrame frame, float[] coords, boolean isBox) {
        return sphere ? new SphereFollower(frame, coords, isBox) : new Follower.Flat(frame, coords, isBox);
    }
}
