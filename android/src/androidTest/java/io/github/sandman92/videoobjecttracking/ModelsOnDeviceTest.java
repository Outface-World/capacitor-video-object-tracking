package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Models loaded, run and timed on the device, on the object clips. The test model and the
 * stand-in are assets when `npm run models:fetch` and `npm run models:check` have put them in
 * `models/android/`; a test whose model is missing is skipped.
 */
@RunWith(AndroidJUnit4.class)
public class ModelsOnDeviceTest {

    private static final String TAG = "ModelsOnDeviceTest";
    /** The YOLOX test model's bound on the box's centre, as a fraction of the frame's width. */
    private static final double TEST_MODEL_BOUND = 0.05;
    /** The stand-in marks 32-pixel cells of a 416 input: its boxes are a cell out at most. */
    private static final double STAND_IN_BOUND = (1.5 * 32) / 416;
    private static final long[] TIMES_MS = { 0, 1000, 2500 };

    private final Context context = InstrumentationRegistry.getInstrumentation().getContext();
    private final ExecutorService thread = Models.newThread();
    private Models.Loaded loaded;

    @After
    public void unload() {
        if (loaded != null) Models.remove(loaded.id).runner.close();
        thread.shutdown();
    }

    private boolean hasAsset(String name) {
        try (InputStream in = context.getAssets().open(name)) {
            return in.read() >= 0;
        } catch (IOException missing) {
            return false;
        }
    }

    private File copy(String asset) throws IOException {
        File file = new File(context.getCacheDir(), asset);
        try (InputStream in = context.getAssets().open(asset); OutputStream out = new FileOutputStream(file)) {
            byte[] chunk = new byte[64 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        }
        return file;
    }

    private JSONObject positions() throws Exception {
        try (InputStream in = context.getAssets().open("positions.json")) {
            byte[] bytes = new byte[in.available()];
            int read = 0;
            while (read < bytes.length) read += in.read(bytes, read, bytes.length - read);
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private Models.Loaded load(String options) throws Exception {
        loaded = Models.load(context, LoadRequest.parse(new JSONObject(options)), thread);
        return loaded;
    }

    private String refusal(String options) {
        try {
            Models.Loaded model = Models.load(context, LoadRequest.parse(new JSONObject(options)), thread);
            Models.remove(model.id).runner.close();
            return null;
        } catch (Refusal refusal) {
            assertFalse(refusal.getMessage().isEmpty());
            return refusal.code;
        } catch (Exception other) {
            throw new AssertionError(other);
        }
    }

    private JSONObject detect(Models.Loaded model, String video, long timeMs) throws Exception {
        DetectRequest request = DetectRequest.parse(
            new JSONObject().put("modelId", model.id).put("video", video).put("timeMs", timeMs),
            Models::labels,
            (path) -> 3000.0
        );
        return Models.detect(context, model, request);
    }

    /** One detect() on an object clip, with the cut-out's box in the frame used. */
    private static final class Found {

        final String clip;
        final long timeMs;
        final JSONArray detections;
        final JSONObject want;

        Found(String clip, long timeMs, JSONArray detections, JSONObject want) {
            this.clip = clip;
            this.timeMs = timeMs;
            this.detections = detections;
            this.want = want;
        }

        @Override
        public String toString() {
            return clip + " at " + timeMs + " ms: " + detections;
        }
    }

    /** The detections in each object clip at each of {@link #TIMES_MS}, landscape first. */
    private List<Found> detections(Models.Loaded model) throws Exception {
        JSONArray frames = positions().getJSONArray("frames");
        List<Found> all = new ArrayList<>();
        for (String clip : new String[] { "object.mp4", "object-turned.mp4" }) {
            String video = copy(clip).getAbsolutePath();
            for (long timeMs : TIMES_MS) {
                JSONObject result = detect(model, video, timeMs);
                double used = result.getDouble("timeMs");
                Found found = new Found(clip, timeMs, result.getJSONArray("detections"), null);
                Log.i(TAG, found + ", frame at " + used + " ms");
                assertTrue(found + " used a frame after the time", used <= timeMs + 0.5);
                assertTrue(found + " used a frame before the one shown", used > timeMs - 34);
                JSONObject want = frames.getJSONObject((int) Math.round((used * 30) / 1000)).getJSONObject("box");
                all.add(new Found(clip, timeMs, found.detections, want));
            }
        }
        return all;
    }

    private static double[] centre(JSONObject box) throws Exception {
        return new double[] { box.getDouble("x") + box.getDouble("width") / 2, box.getDouble("y") + box.getDouble("height") / 2 };
    }

    /** The boxes detected with a confidence of 0.9 or more, as {@code "x,y"}. */
    private static Set<String> sure(JSONArray detections) throws Exception {
        Set<String> boxes = new HashSet<>();
        for (int i = 0; i < detections.length(); i++) {
            JSONObject detection = detections.getJSONObject(i);
            if (detection.getDouble("confidence") < 0.9) continue;
            JSONObject box = detection.getJSONObject("box");
            boxes.add(box.getDouble("x") + "," + box.getDouble("y"));
        }
        return boxes;
    }

    @Test
    public void theDeviceIsDescribed() throws Exception {
        JSONObject info = DeviceInfo.read(context);
        Log.i(TAG, "deviceInfo " + info);
        assertEquals("android", info.getString("platform"));
        assertFalse(info.getString("model").isEmpty());
        assertTrue(info.getDouble("memoryBytes") > 0);
        JSONArray accelerators = info.getJSONArray("accelerators");
        assertEquals(3, accelerators.length());
        assertEquals("gpu", accelerators.getJSONObject(0).getString("accelerator"));
        assertEquals("cpu", accelerators.getJSONObject(1).getString("accelerator"));
        assertEquals("available", accelerators.getJSONObject(1).getString("state"));
        assertEquals("npu", accelerators.getJSONObject(2).getString("accelerator"));
        assertEquals("not-supported", accelerators.getJSONObject(2).getString("state"));
    }

    @Test
    public void filesThatAreNotModelsAreRefusedAndNothingStaysLoaded() throws Exception {
        File clip = copy("object.mp4");
        File folder = new File(context.getCacheDir(), "a-folder");
        assertTrue(folder.isDirectory() || folder.mkdirs());
        assertEquals("no-file", refusal("{\"path\":\"/data/local/tmp/no-such-model.tflite\"}"));
        assertEquals("no-file", refusal("{\"path\":\"models/no-such-model.tflite\"}"));
        assertEquals("not-a-model", refusal(new JSONObject().put("path", clip.getAbsolutePath()).toString()));
        assertEquals("not-a-model", refusal(new JSONObject().put("path", folder.getAbsolutePath()).toString()));
    }

    @Test
    public void theStandInLoadsFromTheBundleAndFindsTheCutOutInBothClips() throws Exception {
        assumeTrue("npm run models:check puts the stand-in in models/android", hasAsset("bright.tflite"));
        Models.Loaded model = load("{\"path\":\"bright.tflite\"}");
        JSONObject json = model.json();
        Log.i(TAG, "stand-in " + json);
        assertEquals("yolox", json.getJSONObject("description").getString("outputType"));
        assertEquals(416, json.getJSONObject("description").getJSONObject("inputSize").getInt("width"));
        List<Found> found = detections(model);
        for (Found one : found) {
            // Each bright cell the cut-out covers is a detection; each lies on the cut-out, give or take a cell.
            assertTrue(one.toString(), one.detections.length() > 0);
            JSONObject want = one.want;
            for (int i = 0; i < one.detections.length(); i++) {
                double[] at = centre(one.detections.getJSONObject(i).getJSONObject("box"));
                assertTrue(
                    one + " is off the cut-out " + want,
                    at[0] >= want.getDouble("x") - STAND_IN_BOUND &&
                        at[0] <= want.getDouble("x") + want.getDouble("width") + STAND_IN_BOUND &&
                        at[1] >= want.getDouble("y") - STAND_IN_BOUND &&
                        at[1] <= want.getDouble("y") + want.getDouble("height") + STAND_IN_BOUND
                );
            }
        }
        // The turned clip shows what the landscape one does, so the model is sure of the same cells.
        // Cells on the edge of the threshold differ with the two encodings, so only the sure ones count.
        for (int i = 0; i < TIMES_MS.length; i++) {
            Set<String> flat = sure(found.get(i).detections);
            assertFalse(found.get(i).toString(), flat.isEmpty());
            assertEquals(found.get(i) + " / " + found.get(i + TIMES_MS.length), flat, sure(found.get(i + TIMES_MS.length).detections));
        }
        JSONObject benchmark = Models.benchmark(model);
        Log.i(TAG, "stand-in benchmark " + benchmark);
        assertEquals(10, benchmark.getInt("runs"));
        assertEquals(json.getJSONArray("runsOn").toString(), benchmark.getJSONArray("runsOn").toString());
    }

    @Test
    public void aDescriptionReplacesTheMetadataAndAMismatchIsRefused() throws Exception {
        assumeTrue("npm run models:check puts the stand-in in models/android", hasAsset("bright.tflite"));
        Models.Loaded model = load("{\"path\":\"bright.tflite\",\"description\":{\"labels\":[\"light\",\"shade\"]}}");
        assertEquals(Arrays.asList("light", "shade"), Arrays.asList(model.description.labels));
        assertEquals("model-mismatch", refusal("{\"path\":\"bright.tflite\",\"description\":{\"labels\":[\"one\"]}}"));
        assertEquals(
            "model-mismatch",
            refusal("{\"path\":\"bright.tflite\",\"description\":{\"inputSize\":{\"width\":320,\"height\":320}}}")
        );
        assertEquals("unsupported-output-type", refusal("{\"path\":\"bright.tflite\",\"description\":{\"outputType\":\"ssd\"}}"));
    }

    @Test
    public void theTestModelFindsTheChairInBothClips() throws Exception {
        assumeTrue("npm run models:fetch puts the test model in models/android", hasAsset("yolox_nano.tflite"));
        Models.Loaded model = load("{\"path\":\"yolox_nano.tflite\"}");
        assertNotNull(model);
        assertEquals(80, model.description.labels.length);
        for (Found one : detections(model)) {
            JSONObject chair = null;
            int chairs = 0;
            for (int i = 0; i < one.detections.length(); i++) {
                JSONObject detection = one.detections.getJSONObject(i);
                if (!detection.getString("label").equals("chair")) continue;
                chairs++;
                if (chair == null) chair = detection.getJSONObject("box");
            }
            assertEquals(one.toString(), 1, chairs);
            double[] at = centre(chair);
            double[] want = centre(one.want);
            double off = Math.hypot(at[0] - want[0], ((at[1] - want[1]) * 1080) / 1920);
            Log.i(TAG, one + ": the chair's centre is off by " + off + " of the width");
            assertTrue(one + ": off by " + off, off <= TEST_MODEL_BOUND);
        }
        String video = copy("object.mp4").getAbsolutePath();
        long began = System.nanoTime();
        detect(model, video, 1000);
        Log.i(TAG, "test model detect on a 1080p frame took " + (System.nanoTime() - began) / 1e6 + " ms");
        Log.i(TAG, "test model benchmark " + Models.benchmark(model) + " runsOn " + model.runsOn());
    }

    @Test
    public void anUnreadableVideoIsRefusedBeforeAFrameIsRead() throws Exception {
        assumeTrue("npm run models:check puts the stand-in in models/android", hasAsset("bright.tflite"));
        Models.Loaded model = load("{\"path\":\"bright.tflite\"}");
        try {
            DetectRequest.parse(
                new JSONObject().put("modelId", model.id).put("video", copy("side-chair.jpg").getAbsolutePath()).put("timeMs", 0),
                Models::labels,
                (path) -> VideoFile.durationMs(context, path)
            );
            fail("a photograph was read as video");
        } catch (Refusal refusal) {
            assertEquals("unreadable-video", refusal.code);
        }
    }
}
