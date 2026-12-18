package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** What {@code loadModel()} accepts, the description it runs a model by, and the tensors it fits, over models.json. */
public class LoadModelTest {

    @Test
    public void everyRequestIsReadOrRefusedAsItSays() throws Exception {
        JSONArray cases = Vectors.read("models.json").getJSONArray("requests");
        assertTrue(cases.length() > 5);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            String code = c.isNull("code") ? null : c.getString("code");
            try {
                LoadRequest request = LoadRequest.parse(c.getJSONObject("options"));
                assertNull(name, code);
                assertEquals(name, c.optString("file", null), request.file);
                assertEquals(name, c.optString("bundle", null), request.bundle);
            } catch (Refusal refusal) {
                assertEquals(name, code, refusal.code);
                assertTrue(name, !refusal.getMessage().isEmpty());
            }
        }
    }

    @Test
    public void everyDescriptionResolvesOrIsRefusedAsItSays() throws Exception {
        JSONArray cases = Vectors.read("models.json").getJSONArray("descriptions");
        assertTrue(cases.length() > 10);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            String code = c.isNull("code") ? null : c.getString("code");
            try {
                ModelDescription.Fields given = ModelDescription.given(c.has("given") ? c.get("given") : null);
                String metadata = c.isNull("metadata") ? null : c.getString("metadata");
                ModelDescription description = ModelDescription.resolve(ModelDescription.metadata(metadata), given);
                assertNull(name, code);
                JSONObject expected = c.getJSONObject("expected");
                assertEquals(name, expected.getString("outputType"), description.outputType);
                assertEquals(name, expected.getJSONArray("labels").toString(), description.json().getJSONArray("labels").toString());
                assertEquals(name, expected.getJSONObject("inputSize").getInt("width"), description.inputWidth);
                assertEquals(name, expected.getJSONObject("inputSize").getInt("height"), description.inputHeight);
            } catch (Refusal refusal) {
                assertEquals(name, code, refusal.code);
                JSONArray missing = c.optJSONArray("missing");
                if (missing != null) {
                    for (int m = 0; m < missing.length(); m++) {
                        assertTrue(name + ": " + refusal.getMessage(), refusal.getMessage().contains(missing.getString(m)));
                    }
                    for (String field : new String[] { "outputType", "labels", "inputSize" }) {
                        boolean listed = missing.toString().contains("\"" + field + "\"");
                        assertEquals(name + ": " + refusal.getMessage(), listed, refusal.getMessage().contains(field));
                    }
                }
            }
        }
    }

    @Test
    public void everyModelFitsOrIsRefusedSayingWhatWasExpectedAndFound() throws Exception {
        JSONArray cases = Vectors.read("models.json").getJSONArray("fits");
        assertTrue(cases.length() > 10);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            String code = c.isNull("code") ? null : c.getString("code");
            JSONObject d = c.getJSONObject("description");
            String[] labels = new String[d.getInt("labelCount")];
            for (int l = 0; l < labels.length; l++) labels[l] = "label " + l;
            JSONObject size = d.getJSONObject("inputSize");
            ModelDescription description = new ModelDescription(
                d.getString("outputType"),
                labels,
                size.getInt("width"),
                size.getInt("height")
            );
            try {
                YoloxLayout layout = YoloxLayout.check(description, tensors(c.getJSONArray("inputs")), tensors(c.getJSONArray("outputs")));
                assertNull(name, code);
                assertEquals(name, c.getBoolean("channelsFirst"), layout.channelsFirst);
                assertEquals(name, labels.length, layout.labels);
            } catch (Refusal refusal) {
                assertEquals(name, code, refusal.code);
                JSONArray says = c.getJSONArray("says");
                for (int s = 0; s < says.length(); s++) {
                    assertTrue(name + ": " + refusal.getMessage(), refusal.getMessage().contains(says.getString(s)));
                }
            }
        }
    }

    @Test
    public void anchorsCountEveryStride() {
        assertEquals(3549, YoloxLayout.anchors(416, 416));
        assertEquals(8400, YoloxLayout.anchors(640, 640));
        assertEquals(5040, YoloxLayout.anchors(640, 384));
    }

    @Test
    public void aDescriptionOptionIsReadBeforeTheFileIsLookedFor() throws Exception {
        try {
            LoadRequest.parse(new JSONObject("{\"path\":\"/m.tflite\",\"description\":{\"labels\":\"x\"}}"));
            fail();
        } catch (Refusal refusal) {
            assertEquals("invalid-options", refusal.code);
        }
    }

    private static List<YoloxLayout.Tensor> tensors(JSONArray list) throws org.json.JSONException {
        List<YoloxLayout.Tensor> out = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject t = list.getJSONObject(i);
            JSONArray shape = t.getJSONArray("shape");
            int[] dims = new int[shape.length()];
            for (int s = 0; s < dims.length; s++) dims[s] = shape.getInt(s);
            out.add(new YoloxLayout.Tensor(t.getString("type"), dims));
        }
        return out;
    }
}
