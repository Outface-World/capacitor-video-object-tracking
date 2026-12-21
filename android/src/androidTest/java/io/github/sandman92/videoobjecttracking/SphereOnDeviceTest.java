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
 * {@code test-fixtures/sphere}: a box and points followed across the edges, along 60° above and
 * below and over the poles, and the test model's chair found once wherever it is, with and without
 * a label filter, each within 3° of the card's true direction. Also the example app's 360° clip
 * ({@code example-app/src/assets/sphere.mp4}): points on it, and its chair found once.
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
        JSONObject seed = truth(clip).getJSONObject(start);
        follows(clip, start, new JSONObject().put("box", seed.getJSONObject("box")), "box");
    }

    /**
     * Tracks {@code clip} from {@code count} points on the card on {@code start}: its centre, and
     * for three, 6° above and below it along the card. Checks every row.
     */
    private void followsPoints(String clip, int start, int count) throws Exception {
        JSONObject seed = truth(clip).getJSONObject(start);
        double yaw = seed.getDouble("yaw");
        double pitch = seed.getDouble("pitch");
        double[] offsets = count == 1 ? new double[] { 0 } : new double[] { 0, 6, -6 };
        JSONArray points = new JSONArray();
        for (double off : offsets) points.put(atFrame(Sphere.direction(yaw, pitch + off)));
        follows(clip, start, new JSONObject().put("points", points), count + " points");
    }

    /** {@code d} as the point of the frame it falls on, fractions from the top left. */
    private static JSONObject atFrame(double[] d) throws Exception {
        double x = (Sphere.yaw(d) + 180) / 360;
        return new JSONObject().put("x", Math.min(x - Math.floor(x), 0.99999)).put("y", (90 - Sphere.pitch(d)) / 180);
    }

    private TrackRequest request(File video, double startMs, JSONObject subject) throws Exception {
        JSONObject options = new JSONObject(subject.toString())
            .put("video", video.getPath())
            .put("startTimeMs", startMs)
            .put("projection", "equirectangular");
        TrackRequest request = TrackRequest.parse(
            options,
            (path) -> VideoFile.durationMs(context, path),
            (path) -> VideoFile.shownSize(context, path)
        );
        assertTrue(request.sphere);
        return request;
    }

    private TrackRun run(File video, TrackRequest request, long endUs) {
        return new TrackRun(
            () -> new FrameSource(context, video.getPath(), FrameSource.SPHERE_SHORT_SIDE),
            request.coords,
            request.isBox,
            true,
            request.startTimeUs,
            0,
            endUs,
            TrackRun.BUFFER_BYTES
        );
    }

    private static final TrackRun.Listener QUIET = new TrackRun.Listener() {
        @Override
        public boolean stopped() {
            return false;
        }

        @Override
        public void progress(double done) {}
    };

    /** Tracks {@code clip} from {@code subject} on frame {@code start}, and checks every row's direction against the card's. */
    private void follows(String clip, int start, JSONObject subject, String what) throws Exception {
        File video = copy(clip + ".mp4");
        JSONArray frames = truth(clip);
        TrackRequest request = request(video, frames.getJSONObject(start).getDouble("timeMs"), subject);
        long began = System.nanoTime();
        List<TrackRow> rows = run(video, request, Long.MAX_VALUE).run(QUIET).rows();
        assertEquals(clip + ": one row a frame", frames.length(), rows.size());
        double worst = 0;
        for (TrackRow row : rows) {
            String at = clip + " " + what + " from frame " + start + " at " + row.timeUs + " us";
            assertTrue("lost: " + at, row.anyTracked());
            assertNotNull(at, row.sphere);
            double off = Sphere.angle(
                direction(frames.getJSONObject(frameAt(row.timeUs / 1e3))),
                Sphere.direction(row.sphere[0], row.sphere[1])
            );
            worst = Math.max(worst, off);
            assertTrue(at + ": " + off + "° off", off <= DIRECTION_BOUND);
        }
        Log.i(TAG, clip + " " + what + " from frame " + start + ": worst " + worst + "°, " + (System.nanoTime() - began) / 1e6 + " ms");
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
    public void pointsAreFollowedAcrossTheEdgesAndOverThePoles() throws Exception {
        for (String clip : CLIPS) followsPoints(clip, 0, 1);
        followsPoints("edge", 0, 3);
        followsPoints("overhead", 0, 3);
        // On the edges, and over the pole.
        followsPoints("edge", 45, 1);
        followsPoints("overhead", 45, 3);
    }

    @Test
    public void aPointOnTheExampleClipHasSomethingToFollowAndIsFollowed() throws Exception {
        File video = copy("sphere.mp4");
        // On the card, and on the background above it, which the card reaches at about 1 s.
        double[][] spots = {
            { 0.5, 0.5 },
            { 0.5, 0.25 },
            { 0.505, 0.26 },
            { 0.45, 0.25 }
        };
        for (double[] spot : spots) {
            JSONObject point = new JSONObject().put("x", spot[0]).put("y", spot[1]);
            TrackRequest request = request(video, 0, new JSONObject().put("points", new JSONArray().put(point)));
            List<TrackRow> rows = run(video, request, 500_000).run(QUIET).rows();
            assertEquals("rows from " + point, 16, rows.size());
            for (TrackRow row : rows) assertTrue("followed from " + point + " at " + row.timeUs + " us", row.anyTracked());
        }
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
    public void theTestModelFindsTheChairOnceWhereverItIsWithAndWithoutALabelFilter() throws Exception {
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
        for (boolean filtered : new boolean[] { true, false }) {
            for (Object[] c : cases) {
                String clip = (String) c[0];
                int frame = (Integer) c[1];
                JSONObject want = truth(clip).getJSONObject(frame);
                foundOnce(clip + ".mp4", want.getDouble("timeMs"), direction(want), filtered);
            }
        }
        // The example app's clip with the card at 45° above, which two views see.
        for (boolean filtered : new boolean[] { true, false }) foundOnce("sphere.mp4", 1500, Sphere.direction(0, 45), filtered);
    }

    /** {@code detect()} at {@code timeMs} of {@code clip} finds one subject, within 3° of {@code want}, with or without a chair filter. */
    private void foundOnce(String clip, double timeMs, double[] want, boolean filtered) throws Exception {
        File video = copy(clip);
        JSONObject options = new JSONObject()
            .put("modelId", loaded.id)
            .put("video", video.getPath())
            .put("timeMs", timeMs)
            .put("projection", "equirectangular");
        if (filtered) options.put("labels", new JSONArray().put("chair"));
        DetectRequest request = DetectRequest.parse(
            options,
            Models::labels,
            (path) -> VideoFile.durationMs(context, path),
            (path) -> VideoFile.shownSize(context, path)
        );
        long began = System.nanoTime();
        JSONObject result = Models.detect(context, loaded, request);
        double ms = (System.nanoTime() - began) / 1e6;
        JSONArray detections = result.getJSONArray("detections");
        String at = clip + " at " + timeMs + " ms" + (filtered ? ", chairs" : ", any label") + ": " + detections;
        Log.i(TAG, at + " in " + ms + " ms");
        assertEquals("once: " + at, 1, detections.length());
        JSONObject found = detections.getJSONObject(0);
        double off = Sphere.angle(want, Sphere.direction(found.getDouble("yaw"), found.getDouble("pitch")));
        assertTrue(at + ": " + off + "° off", off <= DIRECTION_BOUND);
        JSONObject box = found.getJSONObject("box");
        assertTrue(at, box.getDouble("x") >= 0 && box.getDouble("x") < 1);
    }
}
