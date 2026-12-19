package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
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
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Equirectangular video on the device, through the real decoder, on the clips of
 * {@code test-fixtures/sphere}: a box followed across the edges, along 60° above and below and
 * over the poles, and the test model's chair found once wherever it is, each within 3° of the
 * card's true direction.
 */
@RunWith(AndroidJUnit4.class)
public class SphereOnDeviceTest {

    private static final String TAG = "SphereOnDeviceTest";
    private static final double DIRECTION_BOUND = 3;
    private static final String[] CLIPS = { "edge", "above", "below", "overhead", "underfoot" };

    private final Context assets = InstrumentationRegistry.getInstrumentation().getContext();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final ExecutorService thread = Models.newThread();
    private Models.Loaded loaded;

    @After
    public void unload() {
        if (loaded != null) Models.remove(loaded.id).runner.close();
        thread.shutdown();
    }

    private File copy(String asset) throws IOException {
        File file = new File(context.getCacheDir(), asset);
        try (InputStream in = assets.getAssets().open(asset); OutputStream out = new FileOutputStream(file)) {
            byte[] chunk = new byte[64 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        }
        return file;
    }

    private JSONArray truth(String clip) throws Exception {
        try (InputStream in = assets.getAssets().open(clip + ".json")) {
            byte[] bytes = new byte[in.available()];
            int read = 0;
            while (read < bytes.length) read += in.read(bytes, read, bytes.length - read);
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8)).getJSONArray("frames");
        }
    }

    private static double[] direction(JSONObject frame) throws Exception {
        return Sphere.direction(frame.getDouble("yaw"), frame.getDouble("pitch"));
    }

    private static int frameAt(double timeMs) {
        return (int) Math.round((timeMs * 30) / 1000);
    }

    private boolean hasAsset(String name) {
        try (InputStream in = assets.getAssets().open(name)) {
            return in.read() >= 0;
        } catch (IOException missing) {
            return false;
        }
    }

    /** Tracks {@code clip} from the box drawn round the card on {@code start}, and checks every row. */
    private void follows(String clip, int start) throws Exception {
        File video = copy(clip + ".mp4");
        JSONArray frames = truth(clip);
        JSONObject seed = frames.getJSONObject(start);
        JSONObject box = seed.getJSONObject("box");
        TrackRequest request = TrackRequest.parse(
            new JSONObject()
                .put("video", video.getPath())
                .put("startTimeMs", seed.getDouble("timeMs"))
                .put("projection", "equirectangular")
                .put("box", box),
            (path) -> VideoFile.durationMs(context, path),
            (path) -> VideoFile.shownSize(context, path)
        );
        assertTrue(request.sphere);
        long began = System.nanoTime();
        List<TrackRow> rows = new TrackRun(
            () -> new FrameSource(context, video.getPath(), FrameSource.SPHERE_SHORT_SIDE),
            request.coords,
            true,
            true,
            request.startTimeUs,
            0,
            Long.MAX_VALUE,
            TrackRun.BUFFER_BYTES
        )
            .run(
                new TrackRun.Listener() {
                    @Override
                    public boolean stopped() {
                        return false;
                    }

                    @Override
                    public void progress(double done) {}
                }
            )
            .rows();
        assertEquals(clip + ": one row a frame", frames.length(), rows.size());
        double worst = 0;
        for (TrackRow row : rows) {
            String at = clip + " from frame " + start + " at " + row.timeUs + " us";
            assertTrue("lost: " + at, row.anyTracked());
            assertNotNull(at, row.sphere);
            double off = Sphere.angle(
                direction(frames.getJSONObject(frameAt(row.timeUs / 1e3))),
                Sphere.direction(row.sphere[0], row.sphere[1])
            );
            worst = Math.max(worst, off);
            assertTrue(at + ": " + off + "° off", off <= DIRECTION_BOUND);
        }
        Log.i(TAG, clip + " box from frame " + start + ": worst " + worst + "°, " + (System.nanoTime() - began) / 1e6 + " ms");
    }

    @Test
    public void aBoxIsFollowedAcrossTheEdgesAndOverThePoles() throws Exception {
        for (String clip : CLIPS) {
            follows(clip, 0);
            follows(clip, 90);
        }
        // The middle frame's box lies across the edges, or as wide as the frame over a pole.
        follows("edge", 45);
        follows("overhead", 45);
        follows("underfoot", 45);
    }

    @Test
    public void aFlatVideoIsRefusedAsNotEquirectangular() throws Exception {
        File video = copy("object.mp4");
        try {
            TrackRequest.parse(
                new JSONObject()
                    .put("video", video.getPath())
                    .put("startTimeMs", 0)
                    .put("projection", "equirectangular")
                    .put("points", new JSONArray().put(new JSONObject().put("x", 0.5).put("y", 0.5))),
                (path) -> VideoFile.durationMs(context, path),
                (path) -> VideoFile.shownSize(context, path)
            );
            throw new AssertionError("a 16:9 video was taken as equirectangular");
        } catch (Refusal refusal) {
            assertEquals("not-equirectangular", refusal.code);
        }
    }

    @Test
    public void theTestModelFindsTheChairOnceWhereverItIs() throws Exception {
        assumeTrue("npm run models:fetch puts the test model in models/android", hasAsset("yolox_nano.tflite"));
        loaded = Models.load(context, LoadRequest.parse(new JSONObject("{\"path\":\"yolox_nano.tflite\"}")), thread);
        // At the horizon, across the edges, at 60° above and below, overhead and underfoot.
        Object[][] cases = {
            { "edge", 0 },
            { "edge", 45 },
            { "above", 45 },
            { "below", 45 },
            { "overhead", 45 },
            { "underfoot", 45 }
        };
        for (Object[] c : cases) {
            String clip = (String) c[0];
            int frame = (Integer) c[1];
            File video = copy(clip + ".mp4");
            JSONArray frames = truth(clip);
            DetectRequest request = DetectRequest.parse(
                new JSONObject()
                    .put("modelId", loaded.id)
                    .put("video", video.getPath())
                    .put("timeMs", frames.getJSONObject(frame).getDouble("timeMs"))
                    .put("projection", "equirectangular")
                    .put("labels", new JSONArray().put("chair")),
                Models::labels,
                (path) -> VideoFile.durationMs(context, path),
                (path) -> VideoFile.shownSize(context, path)
            );
            long began = System.nanoTime();
            JSONObject result = Models.detect(context, loaded, request);
            double ms = (System.nanoTime() - began) / 1e6;
            JSONArray detections = result.getJSONArray("detections");
            String at = clip + " frame " + frame + ": " + detections;
            Log.i(TAG, at + " in " + ms + " ms");
            assertEquals("once: " + at, 1, detections.length());
            JSONObject chair = detections.getJSONObject(0);
            JSONObject want = frames.getJSONObject(frameAt(result.getDouble("timeMs")));
            double off = Sphere.angle(direction(want), Sphere.direction(chair.getDouble("yaw"), chair.getDouble("pitch")));
            assertTrue(at + ": " + off + "° off", off <= DIRECTION_BOUND);
            JSONObject box = chair.getJSONObject("box");
            assertTrue(at, box.getDouble("x") >= 0 && box.getDouble("x") < 1);
        }
    }
}
