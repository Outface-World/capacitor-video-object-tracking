package io.github.sandman92.videoobjecttracking;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A {@code track()} call's options, checked. A request the plugin cannot run is a {@link Refusal}
 * whose code is one of the API's {@code TrackRefusalReason}s, checked in the order
 * {@code src/definitions.ts} gives. {@code TrackRequest.swift} makes the same checks on iOS, and
 * both run the cases in {@code test-vectors/refusals.json}. Plain Java, so it runs under JUnit.
 */
final class TrackRequest {

    static final int MAX_POINTS = 3;
    /** How far past the video's end a range may run, milliseconds: rounding between a player's duration and the file's. */
    static final double END_SLACK_MS = 100;

    /** {@code track()} refuses the request. */
    static final class Refusal extends Exception {

        final String code;

        Refusal(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** The video's duration, milliseconds, or null if it can't be opened. Asked only once the video is known to be a file or a content URI. */
    interface Duration {
        Double ms(String video);
    }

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

    private TrackRequest(
        String video,
        long startTimeUs,
        long rangeStartUs,
        long rangeEndUs,
        boolean isBox,
        float[] coords,
        boolean stream,
        String notificationTitle
    ) {
        this.video = video;
        this.startTimeUs = startTimeUs;
        this.rangeStartUs = rangeStartUs;
        this.rangeEndUs = rangeEndUs;
        this.isBox = isBox;
        this.coords = coords;
        this.stream = stream;
        this.notificationTitle = notificationTitle;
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

    static TrackRequest parse(JSONObject options, Duration duration) throws Refusal {
        Object videoValue = options.opt("video");
        if (!(videoValue instanceof String) || ((String) videoValue).isEmpty()) throw invalid("video is required");
        String video = (String) videoValue;
        double startTimeMs = number(options, "startTimeMs", true, "startTimeMs");
        Object rangeValue = options.opt("range");
        Double rangeStart = null;
        Double rangeEnd = null;
        if (rangeValue != null && rangeValue != JSONObject.NULL) {
            if (!(rangeValue instanceof JSONObject)) throw invalid("range is not an object");
            rangeStart = number((JSONObject) rangeValue, "startMs", false, "range.startMs");
            rangeEnd = number((JSONObject) rangeValue, "endMs", false, "range.endMs");
        }
        Object boxValue = options.opt("box");
        float[] box = null;
        if (boxValue != null && boxValue != JSONObject.NULL) {
            if (!(boxValue instanceof JSONObject)) throw invalid("box is not an object");
            JSONObject b = (JSONObject) boxValue;
            box = new float[] {
                (float) (double) number(b, "x", true, "box.x"),
                (float) (double) number(b, "y", true, "box.y"),
                (float) (double) number(b, "width", true, "box.width"),
                (float) (double) number(b, "height", true, "box.height")
            };
        }
        Object pointsValue = options.opt("points");
        float[] points = null;
        if (pointsValue != null && pointsValue != JSONObject.NULL) {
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

        int scheme = video.indexOf("://");
        if (scheme > 0) {
            String name = video.substring(0, scheme).toLowerCase(Locale.ROOT);
            if (!name.equals("file") && !name.equals("content")) {
                throw new Refusal("network-url", "video is a URL, not a file on the device");
            }
        }

        boolean hasPoints = points != null && points.length > 0;
        if (box == null && !hasPoints) throw new Refusal("no-subject", "Give a box or one to three points");
        if (box != null && hasPoints) throw new Refusal("box-and-points", "Give a box or points, not both");
        if (hasPoints && points.length / 2 > MAX_POINTS) {
            throw new Refusal("too-many-points", "At most " + MAX_POINTS + " points");
        }
        if (box != null) {
            if (
                !inside(box[0]) ||
                !inside(box[1]) ||
                !(box[2] > 0) ||
                !(box[3] > 0) ||
                box[0] + box[2] > 1 + 1e-6 ||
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
            title instanceof String && !((String) title).isEmpty() ? (String) title : null
        );
    }
}
