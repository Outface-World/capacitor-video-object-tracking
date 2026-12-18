package io.github.sandman92.videoobjecttracking;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * YOLOX's output as detections in the frame. {@code YoloxDecoder.swift} decodes the same, and both
 * run the cases in {@code test-vectors/yolox.json}. {@code docs/how-it-works.md} → "Detections".
 */
final class YoloxDecoder {

    static final float DEFAULT_MIN_CONFIDENCE = 0.25f;
    static final int DEFAULT_MAX_RESULTS = 100;
    /** Two boxes of one label that overlap more than this are one object. */
    static final float SAME_LABEL_IOU = 0.45f;
    /** Two boxes of any labels that overlap more than this are one object, under two labels. */
    static final float ANY_LABEL_IOU = 0.7f;

    /** One subject in the frame. The box is in fractions of the frame as displayed. */
    static final class Detection {

        final String label;
        final float confidence;
        final float x;
        final float y;
        final float width;
        final float height;

        Detection(String label, float confidence, float x, float y, float width, float height) {
            this.label = label;
            this.confidence = confidence;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        /** The API's {@code Detection}: positions to a 100,000th of the frame, as track rows are. */
        JSONObject json() throws JSONException {
            // The far edges are rounded and the sizes taken from them: rounding a size on its own can
            // put x + width past 1, which track() refuses.
            long left = units(x);
            long top = units(y);
            return new JSONObject()
                .put("label", label)
                .put("confidence", Math.round(confidence * 1e3) / 1e3)
                .put(
                    "box",
                    new JSONObject()
                        .put("x", left / 1e5)
                        .put("y", top / 1e5)
                        .put("width", (units(x + width) - left) / 1e5)
                        .put("height", (units(y + height) - top) / 1e5)
                );
        }

        /** {@code value} in 100,000ths. */
        private static long units(float value) {
            return Math.round(value * 1e5);
        }
    }

    private static final class Candidate {

        final int label;
        final float score;
        /** Frame pixels. */
        final float x0;
        final float y0;
        final float x1;
        final float y1;

        Candidate(int label, float score, float x0, float y0, float x1, float y1) {
            this.label = label;
            this.score = score;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
        }

        float area() {
            return (x1 - x0) * (y1 - y0);
        }

        float iou(Candidate other) {
            float w = Math.min(x1, other.x1) - Math.max(x0, other.x0);
            float h = Math.min(y1, other.y1) - Math.max(y0, other.y0);
            if (w <= 0 || h <= 0) return 0;
            float overlap = w * h;
            return overlap / (area() + other.area() - overlap);
        }
    }

    private YoloxDecoder() {}

    /**
     * {@code output}: the model's output, one row of {@code 5 + labels} values per anchor.
     * {@code frameWidth} × {@code frameHeight}: the frame as displayed, letterboxed into the input
     * from its top left. {@code keep}: the label indexes to return, or null for all.
     */
    static List<Detection> decode(
        float[] output,
        YoloxLayout layout,
        String[] labels,
        int frameWidth,
        int frameHeight,
        boolean[] keep,
        float minConfidence,
        int maxResults
    ) {
        int stride = YoloxLayout.HEAD + labels.length;
        float scale = Math.min((float) layout.width / frameWidth, (float) layout.height / frameHeight);
        List<Candidate> candidates = new ArrayList<>();
        int row = 0;
        for (int step : YoloxLayout.STRIDES) {
            int columns = layout.width / step;
            int lines = layout.height / step;
            for (int gy = 0; gy < lines; gy++) {
                for (int gx = 0; gx < columns; gx++, row++) {
                    int at = row * stride;
                    float objectness = output[at + 4];
                    // A label's score is at most 1, so a row under the confidence here stays under it.
                    if (!(objectness >= minConfidence) || objectness <= 0) continue;
                    int best = 0;
                    for (int c = 1; c < labels.length; c++) if (output[at + 5 + c] > output[at + 5 + best]) best = c;
                    float score = objectness * output[at + 5 + best];
                    if (!(score >= minConfidence) || (keep != null && !keep[best])) continue;
                    float cx = (output[at] + gx) * step;
                    float cy = (output[at + 1] + gy) * step;
                    float w = (float) Math.exp(output[at + 2]) * step;
                    float h = (float) Math.exp(output[at + 3]) * step;
                    float x0 = clamp((cx - w / 2) / scale, frameWidth);
                    float y0 = clamp((cy - h / 2) / scale, frameHeight);
                    float x1 = clamp((cx + w / 2) / scale, frameWidth);
                    float y1 = clamp((cy + h / 2) / scale, frameHeight);
                    if (!(x1 > x0) || !(y1 > y0)) continue;
                    candidates.add(new Candidate(best, Math.min(1f, score), x0, y0, x1, y1));
                }
            }
        }
        candidates.sort((a, b) -> Float.compare(b.score, a.score));
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (kept.size() >= maxResults) break;
            boolean same = false;
            for (Candidate other : kept) {
                float iou = candidate.iou(other);
                if (iou > ANY_LABEL_IOU || (other.label == candidate.label && iou > SAME_LABEL_IOU)) {
                    same = true;
                    break;
                }
            }
            if (!same) kept.add(candidate);
        }
        List<Detection> detections = new ArrayList<>(kept.size());
        for (Candidate c : kept) {
            detections.add(
                new Detection(
                    labels[c.label],
                    c.score,
                    c.x0 / frameWidth,
                    c.y0 / frameHeight,
                    (c.x1 - c.x0) / frameWidth,
                    (c.y1 - c.y0) / frameHeight
                )
            );
        }
        return detections;
    }

    /** {@code value} held to {@code [0, limit]}; NaN stays NaN, so its box is dropped. */
    private static float clamp(float value, float limit) {
        return value < 0 ? 0 : value > limit ? limit : value;
    }
}
