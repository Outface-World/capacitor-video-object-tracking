package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** What {@code detect()} accepts (detect-refusals.json) and how a YOLOX output decodes (yolox.json). */
public class DetectTest {

    @Test
    public void everyRequestIsAcceptedOrRefusedAsItSays() throws Exception {
        JSONObject vectors = Vectors.read("detect-refusals.json");
        JSONObject modelsJson = vectors.getJSONObject("models");
        java.util.Map<String, String[]> models = new java.util.HashMap<>();
        for (java.util.Iterator<String> ids = modelsJson.keys(); ids.hasNext(); ) {
            String id = ids.next();
            models.put(id, Vectors.strings(modelsJson.getJSONArray(id)));
        }
        JSONArray cases = vectors.getJSONArray("cases");
        assertTrue(cases.length() > 20);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            String code = c.isNull("code") ? null : c.getString("code");
            Double duration = c.isNull("durationMs") ? null : c.getDouble("durationMs");
            try {
                int[] shown = Vectors.shownSize(c);
                DetectRequest.parse(c.getJSONObject("options"), models::get, (video) -> duration, (video) -> shown);
                assertNull(name, code);
            } catch (Refusal refusal) {
                assertEquals(name, code, refusal.code);
                assertFalse(name, refusal.getMessage().isEmpty());
            }
        }
    }

    @Test
    public void anAcceptedRequestHasItsDefaultsAndTheTimeHeldToTheVideo() throws Exception {
        DetectRequest request = DetectRequest.parse(
            new JSONObject("{\"modelId\":\"m1\",\"video\":\"/v.mp4\",\"timeMs\":10050.5}"),
            (id) -> new String[] { "person", "chair" },
            (video) -> 10000.0
        );
        assertEquals(10_000_000, request.timeUs);
        assertNull(request.keep);
        assertEquals(0.25f, request.minConfidence, 0f);
        assertEquals(100, request.maxResults);

        request = DetectRequest.parse(
            new JSONObject(
                "{\"modelId\":\"m1\",\"video\":\"/v.mp4\",\"timeMs\":1.5,\"labels\":[\"chair\"],\"minConfidence\":0,\"maxResults\":2}"
            ),
            (id) -> new String[] { "person", "chair" },
            (video) -> 10000.0
        );
        assertEquals(1500, request.timeUs);
        assertArrayEquals(new boolean[] { false, true }, request.keep);
        assertEquals(0f, request.minConfidence, 0f);
        assertEquals(2, request.maxResults);
    }

    @Test
    public void everyOutputDecodesToItsDetections() throws Exception {
        JSONArray cases = Vectors.read("yolox.json").getJSONArray("cases");
        assertTrue(cases.length() > 10);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            String[] labels = Vectors.strings(c.getJSONArray("labels"));
            JSONObject input = c.getJSONObject("inputSize");
            ModelDescription description = new ModelDescription("yolox", labels, input.getInt("width"), input.getInt("height"));
            int anchors = YoloxLayout.anchors(description.inputWidth, description.inputHeight);
            int row = YoloxLayout.HEAD + labels.length;
            YoloxLayout layout = YoloxLayout.check(
                description,
                Collections.singletonList(
                    new YoloxLayout.Tensor("float32", new int[] { 1, description.inputHeight, description.inputWidth, 3 })
                ),
                Collections.singletonList(new YoloxLayout.Tensor("float32", new int[] { 1, anchors, row }))
            );
            float[] output = new float[anchors * row];
            JSONObject rows = c.getJSONObject("rows");
            for (java.util.Iterator<String> keys = rows.keys(); keys.hasNext(); ) {
                String index = keys.next();
                JSONArray values = rows.getJSONArray(index);
                assertEquals(name, row, values.length());
                for (int v = 0; v < row; v++) output[Integer.parseInt(index) * row + v] = (float) values.getDouble(v);
            }
            JSONObject options = c.getJSONObject("options");
            boolean[] keep = null;
            if (options.has("labels")) {
                keep = new boolean[labels.length];
                JSONArray wanted = options.getJSONArray("labels");
                for (int w = 0; w < wanted.length(); w++) {
                    for (int l = 0; l < labels.length; l++) if (labels[l].equals(wanted.getString(w))) keep[l] = true;
                }
            }
            JSONObject frame = c.getJSONObject("frame");
            List<YoloxDecoder.Detection> found = YoloxDecoder.decode(
                output,
                layout,
                labels,
                frame.getInt("width"),
                frame.getInt("height"),
                keep,
                (float) options.optDouble("minConfidence", YoloxDecoder.DEFAULT_MIN_CONFIDENCE),
                options.optInt("maxResults", YoloxDecoder.DEFAULT_MAX_RESULTS)
            );
            JSONArray expected = c.getJSONArray("expected");
            List<String> got = new ArrayList<>();
            for (YoloxDecoder.Detection d : found) got.add(d.json().toString());
            assertEquals(name + ": " + got, expected.length(), found.size());
            for (int e = 0; e < expected.length(); e++) {
                JSONObject want = expected.getJSONObject(e);
                JSONObject have = found.get(e).json();
                assertEquals(name, want.getString("label"), have.getString("label"));
                assertEquals(name, want.getDouble("confidence"), have.getDouble("confidence"), 0.0015);
                for (String key : new String[] { "x", "y", "width", "height" }) {
                    assertEquals(
                        name + " " + key,
                        want.getJSONObject("box").getDouble(key),
                        have.getJSONObject("box").getDouble(key),
                        1e-4
                    );
                }
            }
            for (YoloxDecoder.Detection d : found) {
                // Throws if track() would refuse the detection as its subject.
                TrackRequest.parse(
                    new JSONObject().put("video", "/data/clip.mp4").put("startTimeMs", 0).put("subject", d.json()),
                    (video) -> 10000.0
                );
            }
        }
    }
}
