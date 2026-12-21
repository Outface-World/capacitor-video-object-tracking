package io.github.sandman92.videoobjecttracking;

import java.util.List;
import java.util.concurrent.Callable;

/**
 * Finding a lost subject again with a detector, for one track: the settings, the subject's label
 * and look, which both sides share, and whether it is still on. {@link TrackSide} uses it on each
 * side. {@code FindAgain.swift} is the same on iOS. Plain Java, so it runs under JUnit.
 * {@code docs/how-it-works.md} → "Finding a subject again".
 */
final class FindAgain {

    static final float DEFAULT_THRESHOLD = 0.7f;
    /** Video between two runs of the detector on one side, while the subject is followed and while it is lost. */
    static final long CHECK_US = 200_000;
    /** A sampled frame this close to being due counts as due: frames land a little either side of 30 a second. */
    static final long CHECK_SLACK_US = 10_000;
    /** Runs in a row that find no detection of the label on the box, after which the subject is lost. */
    static final int MISSES = 2;
    /** A drawn box takes the label of the detection that overlaps it most, by at least this intersection over union. */
    static final float LABEL_IOU = 0.3f;
    /** Detections less confident than this are not looked at. */
    static final float MIN_CONFIDENCE = YoloxDecoder.DEFAULT_MIN_CONFIDENCE;

    static final String OFF_NO_DETECTION = "no-detection-under-box";
    static final String OFF_MODEL = "model-unavailable";
    static final String OFF_DETECTOR = "detector-failed";

    /** Runs the model on a frame: {@code Models.detector} on a phone, scripted under JUnit. */
    interface Detector {
        /**
         * The detections in {@code frame}, boxes as fractions of it, of {@code label} only, or of every
         * label for null. On an equirectangular frame a box may run on past the right edge onto the left.
         */
        List<YoloxDecoder.Detection> detect(LumaFrame frame, String label) throws Exception;

        /** The detections of {@code label} round {@code box}: the whole frame's, unless the detector can look closer. */
        default List<YoloxDecoder.Detection> detectNear(LumaFrame frame, String label, float[] box) throws Exception {
            return detect(frame, label);
        }
    }

    interface Listener {
        boolean stopped();

        /** The label of a drawn box, once the start frame's detections give it. */
        void label(String label);

        /** Find-again is off for the rest of the track. */
        void off(String reason, String message);
    }

    final Detector detector;
    final float threshold;
    /** {@code Long.MAX_VALUE} for no limit. */
    final long maxGapUs;
    /** The frames are equirectangular: a box may run on past the right edge onto the left. */
    final boolean wraps;
    final Appearance.Template template = new Appearance.Template();
    private final Listener listener;
    /** Null until the start frame gives it, for a drawn box. */
    private String label;
    private String offReason;

    FindAgain(Detector detector, String label, float threshold, long maxGapUs, Listener listener) {
        this(detector, label, threshold, maxGapUs, false, listener);
    }

    FindAgain(Detector detector, String label, float threshold, long maxGapUs, boolean wraps, Listener listener) {
        this.detector = detector;
        this.label = label;
        this.threshold = threshold;
        this.maxGapUs = maxGapUs;
        this.wraps = wraps;
        this.listener = listener;
    }

    boolean on() {
        return offReason == null;
    }

    String label() {
        return label;
    }

    /** Off for the rest of the track. */
    void off(String reason, String message) {
        if (offReason != null) return;
        offReason = reason;
        listener.off(reason, message);
    }

    /**
     * On the start frame: the label, for a drawn box, and the subject's first look, from the
     * detection under the box or from the detection the track started with. A detection whose
     * label this model does not find there, such as one from another model, turns find-again off.
     */
    void start(LumaFrame seed, float[] box) throws InterruptedException {
        float[] subject = box;
        if (label != null) {
            List<YoloxDecoder.Detection> found = detect(seed, label);
            if (found == null) return;
            if (under(found, box, wraps) == null) {
                off(OFF_NO_DETECTION, "The model finds no " + label + " on the start frame under the detection's box");
                return;
            }
        } else {
            List<YoloxDecoder.Detection> found = detect(seed, null);
            if (found == null) return;
            YoloxDecoder.Detection under = under(found, box, wraps);
            if (under == null) {
                off(OFF_NO_DETECTION, "No detection on the start frame overlaps the box enough to take its label");
                return;
            }
            label = under.label;
            listener.label(label);
            subject = boxOf(under);
        }
        template.add(look(seed, subject));
    }

    /** What is inside {@code box} on {@code frame} looks like. */
    float[] look(LumaFrame frame, float[] box) {
        return Appearance.of(frame, box, wraps);
    }

    /** The detection that overlaps {@code box} most, at {@link #LABEL_IOU} or more; null if none does. */
    static YoloxDecoder.Detection under(List<YoloxDecoder.Detection> found, float[] box) {
        return under(found, box, false);
    }

    /** The same, on an equirectangular frame for {@code wraps}. */
    static YoloxDecoder.Detection under(List<YoloxDecoder.Detection> found, float[] box, boolean wraps) {
        YoloxDecoder.Detection best = null;
        float most = LABEL_IOU;
        for (YoloxDecoder.Detection detection : found) {
            float overlap = iou(boxOf(detection), box, wraps);
            if (overlap >= most) {
                most = overlap;
                best = detection;
            }
        }
        return best;
    }

    /**
     * The detections in {@code frame}, or null where the run failed, which turns find-again off,
     * or the track was stopped meanwhile.
     */
    List<YoloxDecoder.Detection> detect(LumaFrame frame, String only) throws InterruptedException {
        return run(() -> detector.detect(frame, only));
    }

    /** The same, for the detections of the label round {@code box}. */
    List<YoloxDecoder.Detection> detectNear(LumaFrame frame, float[] box) throws InterruptedException {
        return run(() -> detector.detectNear(frame, label, box));
    }

    private List<YoloxDecoder.Detection> run(Callable<List<YoloxDecoder.Detection>> detection) throws InterruptedException {
        try {
            return detection.call();
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception failed) {
            if (!listener.stopped()) off(OFF_DETECTOR, "The detector failed: " + failed.getMessage());
            return null;
        }
    }

    static float[] boxOf(YoloxDecoder.Detection detection) {
        return new float[] { detection.x, detection.y, detection.width, detection.height };
    }

    /** {@link #iou}, and for {@code wraps} the larger with {@code a} a turn either way round the sphere. */
    static float iou(float[] a, float[] b, boolean wraps) {
        float most = iou(a, b);
        if (wraps) for (int turn = -1; turn <= 1; turn += 2) most = Math.max(most, iou(turned(a, turn), b));
        return most;
    }

    /** {@code box} moved {@code turns} widths of the frame to the right. */
    private static float[] turned(float[] box, int turns) {
        return new float[] { box[0] + turns, box[1], box[2], box[3] };
    }

    static float iou(float[] a, float[] b) {
        float w = Math.min(a[0] + a[2], b[0] + b[2]) - Math.max(a[0], b[0]);
        float h = Math.min(a[1] + a[3], b[1] + b[3]) - Math.max(a[1], b[1]);
        if (w <= 0 || h <= 0) return 0;
        float overlap = w * h;
        return overlap / (a[2] * a[3] + b[2] * b[3] - overlap);
    }

    /** {@link #onBox}, and for {@code wraps} with {@code a} a turn either way round the sphere. */
    static boolean onBox(float[] a, float[] b, boolean wraps) {
        if (onBox(a, b)) return true;
        return wraps && (onBox(turned(a, -1), b) || onBox(turned(a, 1), b));
    }

    /** Whether the centre of either box lies inside the other. */
    static boolean onBox(float[] a, float[] b) {
        return inside(a[0] + a[2] / 2, a[1] + a[3] / 2, b) || inside(b[0] + b[2] / 2, b[1] + b[3] / 2, a);
    }

    private static boolean inside(float x, float y, float[] box) {
        return x >= box[0] && x <= box[0] + box[2] && y >= box[1] && y <= box[1] + box[3];
    }
}
