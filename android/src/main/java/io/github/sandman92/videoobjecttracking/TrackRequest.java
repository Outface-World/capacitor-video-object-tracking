package io.github.sandman92.videoobjecttracking;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A {@code track()} call's options, checked in the order {@code src/definitions.ts} lists the
 * refusal reasons. {@code TrackRequest.swift} makes the same checks on iOS, and both run the
 * cases in {@code test-vectors/refusals.json}. Plain Java, so it runs under JUnit.
 */
final class TrackRequest {

    static final int MAX_POINTS = 3;
    /** How far past the video's end a range may run, milliseconds: rounding between a player's duration and the file's. */
    static final double END_SLACK_MS = 100;

    /** {@code track()} refuses the request. */
    static final class Refusal extends io.github.sandman92.videoobjecttracking.Refusal {

        Refusal(String code, String message) {
            super(code, message);
        }
    }

    /** The video's duration, milliseconds, or null if it can't be opened. Asked only once the video is known to be a file or a content URI. */
    interface Duration {
        Double ms(String video);
    }

    /** Whether a model of this id is loaded. */
    interface Loaded {
        boolean has(String modelId);
    }

    /** The video's frame as displayed, {@code [width, height]}, or null if it can't be opened. */
    interface Shape {
        int[] shown(String video);
    }

    /** The one value of the {@code projection} option. */
    static final String EQUIRECTANGULAR = "equirectangular";
    /** How far an equirectangular frame's width may be from twice its height, as a share of it. */
    static final double SHAPE_SLACK = 0.01;

    final String video;
    /** Microseconds. */
    final long startTimeUs;
    final long rangeStartUs;
    /** {@code Long.MAX_VALUE} when the range has no end and the video's duration is not known. */
    final long rangeEndUs;
    final boolean isBox;
    /** {@code [x, y, width, height]} for a box, {@code [x0, y0, …]} for points, normalised. */
    final float[] coords;
    final boolean stream;
    /** Null for the default. */
    final String notificationTitle;
    /** The detection's label, for a track started from one; else null. */
    final String label;
    /** The model that finds the subject again, or null for a track without find-again. */
    final String findAgainModelId;
    final float threshold;
    /** {@code Long.MAX_VALUE} for no limit. */
    final long maxGapUs;
    /** The video is equirectangular: {@code projection: 'equirectangular'}. */
    final boolean sphere;

    private TrackRequest(
        String video,
        long startTimeUs,
        long rangeStartUs,
        long rangeEndUs,
        boolean isBox,
        float[] coords,
        boolean stream,
        String notificationTitle,
        String label,
        String findAgainModelId,
        float threshold,
        long maxGapUs,
        boolean sphere
    ) {
        this.video = video;
        this.startTimeUs = startTimeUs;
        this.rangeStartUs = rangeStartUs;
        this.rangeEndUs = rangeEndUs;
        this.isBox = isBox;
        this.coords = coords;
        this.stream = stream;
        this.notificationTitle = notificationTitle;
        this.label = label;
        this.findAgainModelId = findAgainModelId;
        this.threshold = threshold;
        this.maxGapUs = maxGapUs;
        this.sphere = sphere;
    }

    private static Refusal invalid(String message) {
        return new Refusal("invalid-options", message);
    }

    /** A finite number at {@code key}; null if the key is absent and {@code required} is false. */
    private static Double number(JSONObject from, String key, boolean required, String name) throws Refusal {
        Object value = from.opt(key);
        if (value == null || value == JSONObject.NULL) {
            if (required) throw invalid(name + " is required");
            return null;
        }
        if (!(value instanceof Number)) throw invalid(name + " is not a number");
        double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) throw invalid(name + " is not a finite number");
        return number;
    }

    private static boolean inside(double value) {
        return value >= 0 && value <= 1;
    }

    /** The value at {@code key}, or null if it is absent or null. */
    private static Object present(JSONObject from, String key) {
        Object value = from.opt(key);
        return value == JSONObject.NULL ? null : value;
    }

    /** {@code [x, y, width, height]} of the box at {@code value}, named {@code name} in a refusal. */
    private static float[] box(Object value, String name) throws Refusal {
        if (!(value instanceof JSONObject)) throw invalid(name + " is not an object");
        JSONObject b = (JSONObject) value;
        return new float[] {
            (float) (double) number(b, "x", true, name + ".x"),
            (float) (double) number(b, "y", true, name + ".y"),
            (float) (double) number(b, "width", true, name + ".width"),
            (float) (double) number(b, "height", true, name + ".height")
        };
    }

    /**
     * Whether {@code projection} asks for an equirectangular video: absent or null for a flat
     * one, {@link #EQUIRECTANGULAR}, or refused as {@code invalid-options}.
     */
    static boolean projection(JSONObject options) throws Refusal {
        Object value = present(options, "projection");
        if (value == null) return false;
        if (!EQUIRECTANGULAR.equals(value)) throw invalid("projection is not '" + EQUIRECTANGULAR + "'");
        return true;
    }

    /** Whether a frame of {@code shown} is twice as wide as it is high, to within {@link #SHAPE_SLACK}; true when not known. */
    static boolean equirectangular(int[] shown) {
        if (shown == null) return true;
        double twice = 2.0 * shown[1];
        return twice > 0 && Math.abs(shown[0] - twice) <= SHAPE_SLACK * twice;
    }

    /** {@link #parse(JSONObject, Duration, Shape, Loaded)} with no frame size known and no model loaded. */
    static TrackRequest parse(JSONObject options, Duration duration) throws Refusal {
        return parse(options, duration, (video) -> null, (id) -> false);
    }

    /** {@link #parse(JSONObject, Duration, Shape, Loaded)} with no model loaded. */
    static TrackRequest parse(JSONObject options, Duration duration, Shape shape) throws Refusal {
        return parse(options, duration, shape, (id) -> false);
    }

    static TrackRequest parse(JSONObject options, Duration duration, Shape shape, Loaded models) throws Refusal {
        Object videoValue = options.opt("video");
        if (!(videoValue instanceof String) || ((String) videoValue).isEmpty()) throw invalid("video is required");
        String video = (String) videoValue;
        double startTimeMs = number(options, "startTimeMs", true, "startTimeMs");
        Object rangeValue = present(options, "range");
        Double rangeStart = null;
        Double rangeEnd = null;
        if (rangeValue != null) {
            if (!(rangeValue instanceof JSONObject)) throw invalid("range is not an object");
            rangeStart = number((JSONObject) rangeValue, "startMs", false, "range.startMs");
            rangeEnd = number((JSONObject) rangeValue, "endMs", false, "range.endMs");
        }
        Object boxValue = present(options, "box");
        float[] box = boxValue == null ? null : box(boxValue, "box");
        Object pointsValue = present(options, "points");
        float[] points = null;
        if (pointsValue != null) {
            if (!(pointsValue instanceof JSONArray)) throw invalid("points is not a list");
            JSONArray list = (JSONArray) pointsValue;
            points = new float[2 * list.length()];
            for (int i = 0; i < list.length(); i++) {
                Object point = list.opt(i);
                if (!(point instanceof JSONObject)) throw invalid("points[" + i + "] is not an object");
                points[2 * i] = (float) (double) number((JSONObject) point, "x", true, "points[" + i + "].x");
                points[2 * i + 1] = (float) (double) number((JSONObject) point, "y", true, "points[" + i + "].y");
            }
        }
        Object subjectValue = present(options, "subject");
        float[] detected = null;
        String label = null;
        if (subjectValue != null) {
            if (!(subjectValue instanceof JSONObject)) throw invalid("subject is not a detection");
            JSONObject subject = (JSONObject) subjectValue;
            Object detectedBox = present(subject, "box");
            if (detectedBox == null) throw invalid("subject.box is required");
            detected = box(detectedBox, "subject.box");
            Object labelValue = present(subject, "label");
            if (!(labelValue instanceof String)) throw invalid("subject.label is required");
            label = (String) labelValue;
        }
        Object findValue = present(options, "findAgain");
        String modelId = null;
        Double threshold = null;
        Double maxGap = null;
        if (findValue != null) {
            if (!(findValue instanceof JSONObject)) throw invalid("findAgain is not an object");
            JSONObject find = (JSONObject) findValue;
            Object id = present(find, "modelId");
            if (!(id instanceof String) || ((String) id).isEmpty()) throw invalid("findAgain.modelId is required");
            modelId = (String) id;
            threshold = number(find, "threshold", false, "findAgain.threshold");
            maxGap = number(find, "maxGapMs", false, "findAgain.maxGapMs");
        }
        boolean sphere = projection(options);

        int scheme = video.indexOf("://");
        if (scheme > 0) {
            String name = video.substring(0, scheme).toLowerCase(Locale.ROOT);
            if (!name.equals("file") && !name.equals("content")) {
                throw new Refusal("network-url", "video is a URL, not a file on the device");
            }
        }

        boolean hasPoints = points != null && points.length > 0;
        int given = (box != null ? 1 : 0) + (hasPoints ? 1 : 0) + (detected != null ? 1 : 0);
        if (given == 0) throw new Refusal("no-subject", "Give a box, one to three points or a detection");
        if (given > 1) throw new Refusal("box-and-points", "Give one of a box, points and a detection");
        if (detected != null) box = detected;
        if (hasPoints && points.length / 2 > MAX_POINTS) {
            throw new Refusal("too-many-points", "At most " + MAX_POINTS + " points");
        }
        if (box != null) {
            // On an equirectangular frame a box may run on past the right edge onto the left.
            double widest = sphere ? 2 : 1;
            if (
                !inside(box[0]) ||
                !inside(box[1]) ||
                !(box[2] > 0) ||
                !(box[3] > 0) ||
                box[2] > 1 + 1e-6 ||
                box[0] + box[2] > widest + 1e-6 ||
                box[1] + box[3] > 1 + 1e-6
            ) {
                throw new Refusal("position-outside-frame", "The box is not inside the frame");
            }
        } else {
            for (int i = 0; i < points.length / 2; i++) {
                if (!inside(points[2 * i]) || !inside(points[2 * i + 1])) {
                    throw new Refusal("position-outside-frame", "Point " + (i + 1) + " is not inside the frame");
                }
            }
        }

        Double durationMs = duration.ms(video);
        double start = rangeStart == null ? 0 : rangeStart;
        double end = rangeEnd != null ? rangeEnd : durationMs != null ? durationMs + END_SLACK_MS : Double.POSITIVE_INFINITY;
        if (end <= start) {
            throw new Refusal("empty-range", "The range ends at or before its beginning");
        }
        if (startTimeMs < start || startTimeMs > end) {
            throw new Refusal("start-outside-range", "startTimeMs is not inside the range");
        }
        if (start < 0 || (durationMs != null && (start >= durationMs || end > durationMs + END_SLACK_MS))) {
            throw new Refusal("range-outside-video", "The range is not inside the video");
        }
        if (sphere && !equirectangular(shape.shown(video))) {
            throw new Refusal("not-equirectangular", "The video's frame is not twice as wide as it is high");
        }

        if (modelId != null) {
            if (hasPoints) throw new Refusal("find-again-with-points", "Points are not found again: give a box or a detection");
            if (!models.has(modelId)) throw new Refusal("unknown-model", "No model " + modelId + " is loaded");
            if (threshold != null && !inside(threshold)) {
                throw new Refusal("threshold-outside-range", "findAgain.threshold is not between 0 and 1");
            }
            if (maxGap != null && !(maxGap > 0)) throw new Refusal("max-gap-not-positive", "findAgain.maxGapMs is not above 0");
        }

        Object title = options.opt("notificationTitle");
        boolean ends = !Double.isInfinite(end);
        return new TrackRequest(
            video,
            Math.round(startTimeMs * 1e3),
            Math.round(start * 1e3),
            ends ? Math.round(Math.min(end, durationMs == null ? end : durationMs) * 1e3) : Long.MAX_VALUE,
            box != null,
            box != null ? box : points,
            options.optBoolean("stream", false),
            title instanceof String && !((String) title).isEmpty() ? (String) title : null,
            label,
            modelId,
            threshold == null ? FindAgain.DEFAULT_THRESHOLD : (float) (double) threshold,
            maxGap == null ? Long.MAX_VALUE : Math.max(1, Math.round(maxGap * 1e3)),
            sphere
        );
    }
}
