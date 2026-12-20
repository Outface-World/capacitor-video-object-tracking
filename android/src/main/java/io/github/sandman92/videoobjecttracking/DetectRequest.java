package io.github.sandman92.videoobjecttracking;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A {@code detect()} call's options, checked in the order {@code src/definitions.ts} lists the
 * refusal reasons. {@code DetectRequest.swift} makes the same checks on iOS, and both run the
 * cases in {@code test-vectors/detect-refusals.json}. Plain Java, so it runs under JUnit.
 */
final class DetectRequest {

    /** The labels of a loaded model, or null when no model of the id is loaded. */
    interface Labels {
        String[] of(String modelId);
    }

    final String modelId;
    final String video;
    /** Microseconds. */
    final long timeUs;
    /** Which of the model's labels to return, by index; null for all. */
    final boolean[] keep;
    final float minConfidence;
    final int maxResults;
    /** The video is equirectangular: {@code projection: 'equirectangular'}. */
    final boolean sphere;

    private DetectRequest(String modelId, String video, long timeUs, boolean[] keep, float minConfidence, int maxResults, boolean sphere) {
        this.modelId = modelId;
        this.video = video;
        this.timeUs = timeUs;
        this.keep = keep;
        this.minConfidence = minConfidence;
        this.maxResults = maxResults;
        this.sphere = sphere;
    }

    private static Refusal invalid(String message) {
        return new Refusal("invalid-options", message);
    }

    private static Double number(JSONObject from, String key, boolean required) throws Refusal {
        Object value = from.opt(key);
        if (value == null || value == JSONObject.NULL) {
            if (required) throw invalid(key + " is required");
            return null;
        }
        if (!(value instanceof Number)) throw invalid(key + " is not a number");
        double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) throw invalid(key + " is not a finite number");
        return number;
    }

    private static String string(JSONObject from, String key) throws Refusal {
        Object value = from.opt(key);
        if (!(value instanceof String) || ((String) value).isEmpty()) throw invalid(key + " is required");
        return (String) value;
    }

    static DetectRequest parse(JSONObject options, Labels models, TrackRequest.Duration duration) throws Refusal {
        return parse(options, models, duration, (video) -> null);
    }

    static DetectRequest parse(JSONObject options, Labels models, TrackRequest.Duration duration, TrackRequest.Shape shape) throws Refusal {
        String modelId = string(options, "modelId");
        String video = string(options, "video");
        double timeMs = number(options, "timeMs", true);
        Object labelsValue = options.opt("labels");
        String[] wanted = null;
        if (labelsValue != null && labelsValue != JSONObject.NULL) {
            if (!(labelsValue instanceof JSONArray)) throw invalid("labels is not a list");
            JSONArray list = (JSONArray) labelsValue;
            if (list.length() == 0) throw invalid("labels is empty: leave it out to keep every label");
            wanted = new String[list.length()];
            for (int i = 0; i < list.length(); i++) {
                Object label = list.opt(i);
                if (!(label instanceof String)) throw invalid("labels[" + i + "] is not a string");
                wanted[i] = (String) label;
            }
        }
        Double minConfidence = number(options, "minConfidence", false);
        Double maxResults = number(options, "maxResults", false);
        if (maxResults != null && maxResults != Math.rint(maxResults)) throw invalid("maxResults is not a whole number");
        boolean sphere = TrackRequest.projection(options);

        int scheme = video.indexOf("://");
        if (scheme > 0) {
            String name = video.substring(0, scheme).toLowerCase(Locale.ROOT);
            if (!name.equals("file") && !name.equals("content")) {
                throw new Refusal("network-url", "video is a URL, not a file on the device");
            }
        }

        String[] labels = models.of(modelId);
        if (labels == null) throw new Refusal("unknown-model", "No model " + modelId + " is loaded");
        boolean[] keep = null;
        if (wanted != null) {
            List<String> known = Arrays.asList(labels);
            keep = new boolean[labels.length];
            for (String label : wanted) {
                int index = known.indexOf(label);
                if (index < 0) throw new Refusal("unknown-label", "The model has no label " + label);
                keep[index] = true;
            }
        }
        float confidence = minConfidence == null ? YoloxDecoder.DEFAULT_MIN_CONFIDENCE : (float) (double) minConfidence;
        if (!(confidence >= 0 && confidence <= 1)) {
            throw new Refusal("confidence-outside-range", "minConfidence is not between 0 and 1");
        }
        if (maxResults != null && maxResults < 1) throw new Refusal("max-results-below-one", "maxResults is under 1");

        Double durationMs = duration.ms(video);
        if (durationMs == null) throw new Refusal("unreadable-video", "The device cannot read this file as video");
        if (timeMs < 0 || timeMs > durationMs + TrackRequest.END_SLACK_MS) {
            throw new Refusal("time-outside-video", "timeMs is not inside the video");
        }
        if (sphere && !TrackRequest.equirectangular(shape.shown(video))) {
            throw new Refusal("not-equirectangular", "The video's frame is not twice as wide as it is high");
        }
        return new DetectRequest(
            modelId,
            video,
            Math.round(Math.min(timeMs, durationMs) * 1e3),
            keep,
            confidence,
            maxResults == null ? YoloxDecoder.DEFAULT_MAX_RESULTS : (int) Math.min(Integer.MAX_VALUE, (double) maxResults),
            sphere
        );
    }
}
