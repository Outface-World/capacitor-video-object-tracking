package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.WorkManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The tracker on a device or emulator, through the real decoder and WorkManager: rotation, the
 * 2 % bound on video files encoded from the generated scene, and a job's whole life (queued behind
 * another, streamed, done, cancelled, released, failed).
 *
 * <pre>npm run test:android:device</pre>
 */
@RunWith(AndroidJUnit4.class)
public class TrackOnDeviceTest {

    private static final double BOUND = 0.02;
    private static final KnownMotion LANDSCAPE = new KnownMotion(320, 180, 90, 30);
    private static final KnownMotion UPRIGHT = new KnownMotion(180, 320, 90, 30);
    /** 20 s: long enough that a second track is asked for while it runs. */
    private static final KnownMotion LONG = new KnownMotion(320, 180, 600, 30);

    private static File landscape;
    private static File turned;
    private static File longClip;

    private static final TrackRun.Listener RUN = new TrackRun.Listener() {
        @Override
        public boolean stopped() {
            return false;
        }

        @Override
        public void progress(double done) {}
    };

    /** What the jobs sent, in order: {@code id state} and {@code id rows run direction count}. */
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final List<String> streamed = Collections.synchronizedList(new ArrayList<>());
    private TrackJobs jobs;

    private static Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @BeforeClass
    public static void writeTheClips() throws Exception {
        File folder = new File(context().getFilesDir(), "track-test");
        landscape = SceneVideo.write(new File(folder, "landscape.mp4"), LANDSCAPE, false);
        turned = SceneVideo.write(new File(folder, "turned.mp4"), UPRIGHT, true);
        longClip = SceneVideo.write(new File(folder, "long.mp4"), LONG, false);
    }

    @Before
    public void startClean() throws Exception {
        WorkManager.getInstance(context()).cancelUniqueWork(TrackJobs.CHAIN).getResult().get();
        WorkManager.getInstance(context()).pruneWork().getResult().get();
        jobs = new TrackJobs(context());
        jobs.prune();
        TrackEvents.listen(
            new TrackEvents.Sink() {
                @Override
                public void progress(String id, String state, double progress, String failureJson) {
                    String event = id + " " + state;
                    if (!"running".equals(state) || !events.contains(event)) events.add(event);
                }

                @Override
                public void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
                    events.add(id + " rows " + run + " " + (forward ? "forward" : "backward"));
                    streamed.add(rowsJson);
                }
            }
        );
    }

    @After
    public void stopListening() throws Exception {
        TrackEvents.listen(null);
        WorkManager.getInstance(context()).cancelUniqueWork(TrackJobs.CHAIN).getResult().get();
    }

    private static float[] box(KnownMotion scene, int start) {
        float w = (float) scene.side / scene.width;
        float h = (float) scene.side / scene.height;
        return new float[] { (float) scene.centreX(start) - w / 2, (float) scene.centreY(start) - h / 2, w, h };
    }

    /** Three points on the square, as offsets from its centre in pixels. */
    private static float[][] offsets(KnownMotion scene) {
        float q = scene.side / 4f;
        return new float[][] {
            { -q, -q },
            { q, 0 },
            { 0, q }
        };
    }

    private static float[] points(KnownMotion scene, int start) {
        float[][] offsets = offsets(scene);
        float[] coords = new float[6];
        for (int i = 0; i < 3; i++) {
            coords[2 * i] = (float) scene.centreX(start) + offsets[i][0] / scene.width;
            coords[2 * i + 1] = (float) scene.centreY(start) + offsets[i][1] / scene.height;
        }
        return coords;
    }

    private static List<TrackRow> track(File video, KnownMotion scene, float[] coords, boolean isBox) throws Exception {
        List<TrackRow> rows = new TrackRun(
            () -> new FrameSource(context(), video.getPath()),
            coords,
            isBox,
            scene.timeUs(scene.frames / 3),
            0,
            Long.MAX_VALUE,
            TrackRun.BUFFER_BYTES
        )
            .run(RUN)
            .rows();
        assertEquals("one row per frame, both ways from the start frame", scene.frames, rows.size());
        return rows;
    }

    private static void staysOnTheSquare(File video, KnownMotion scene) throws Exception {
        for (TrackRow row : track(video, scene, box(scene, scene.frames / 3), true)) {
            assertTrue("followed to both ends of the range", row.anyTracked());
            int frame = scene.frameAt(row.timeUs);
            assertEquals("centre x on frame " + frame, scene.centreX(frame), row.values[0] + row.values[2] / 2, BOUND);
            assertEquals(
                "centre y on frame " + frame,
                scene.centreY(frame),
                row.values[1] + row.values[3] / 2,
                (BOUND * scene.width) / scene.height
            );
        }
        float[][] offsets = offsets(scene);
        for (TrackRow row : track(video, scene, points(scene, scene.frames / 3), false)) {
            int frame = scene.frameAt(row.timeUs);
            for (int i = 0; i < 3; i++) {
                assertTrue("point " + i + " on frame " + frame, row.tracked[i]);
                assertEquals(
                    "point " + i + " x on frame " + frame,
                    scene.centreX(frame) + offsets[i][0] / scene.width,
                    row.values[2 * i],
                    BOUND
                );
                assertEquals(
                    "point " + i + " y on frame " + frame,
                    scene.centreY(frame) + offsets[i][1] / scene.height,
                    row.values[2 * i + 1],
                    (BOUND * scene.width) / scene.height
                );
            }
        }
    }

    @Test
    public void aBoxAndThreePointsInALandscapeVideoFile() throws Exception {
        staysOnTheSquare(landscape, LANDSCAPE);
    }

    @Test
    public void aBoxAndThreePointsInAVideoFileShownTurned() throws Exception {
        // Stored 320 × 180 with a quarter-turn rotation: positions are fractions of the frame as shown, 180 × 320.
        try (FrameSource frames = new FrameSource(context(), turned.getPath())) {
            assertEquals(180, frames.width());
            assertEquals(320, frames.height());
        }
        staysOnTheSquare(turned, UPRIGHT);
    }

    private static double correlation(byte[] a, int[] b) {
        double ma = 0;
        double mb = 0;
        for (int i = 0; i < a.length; i++) {
            ma += a[i] & 0xff;
            mb += b[i];
        }
        ma /= a.length;
        mb /= a.length;
        double sab = 0;
        double saa = 0;
        double sbb = 0;
        for (int i = 0; i < a.length; i++) {
            double da = (a[i] & 0xff) - ma;
            double db = b[i] - mb;
            sab += da * db;
            saa += da * da;
            sbb += db * db;
        }
        return sab / Math.sqrt(saa * sbb);
    }

    @Test
    public void aVideoFileIsReadAsThePlayerShowsIt() throws Exception {
        List<Long> times = new ArrayList<>();
        LumaFrame[] read = { null };
        try (FrameSource frames = new FrameSource(context(), turned.getPath())) {
            frames.decode(0, Long.MAX_VALUE, TrackRun.MIN_GAP_US, (frame) -> {
                times.add(frame.timeUs);
                if (times.size() == 31) read[0] = frame;
                return true;
            });
        }
        // Every frame, in the order shown, with its own time.
        assertEquals(UPRIGHT.frames, times.size());
        for (int f = 0; f < times.size(); f++) assertEquals(UPRIGHT.timeUs(f), times.get(f), 50);

        // Frame 30 as read is the scene's frame 30 the way up the scene has it.
        byte[] scene = UPRIGHT.luma(30);
        int[] drawn = new int[scene.length];
        for (int i = 0; i < scene.length; i++) drawn[i] = scene[i] & 0xff;
        assertTrue(correlation(read[0].data, drawn) > 0.95);
        int[] upsideDown = new int[drawn.length];
        for (int i = 0; i < drawn.length; i++) upsideDown[i] = drawn[drawn.length - 1 - i];
        assertTrue("not upside down", correlation(read[0].data, upsideDown) < 0.5);

        // And the way up a player shows it.
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(turned.getPath());
            Bitmap shown = retriever.getFrameAtTime(UPRIGHT.timeUs(30), MediaMetadataRetriever.OPTION_CLOSEST);
            assertNotNull(shown);
            assertEquals(180, shown.getWidth());
            assertEquals(320, shown.getHeight());
            int[] pixels = new int[180 * 320];
            shown.getPixels(pixels, 0, 180, 0, 0, 180, 320);
            for (int i = 0; i < pixels.length; i++) pixels[i] = (pixels[i] >> 8) & 0xff;
            assertTrue(correlation(read[0].data, pixels) > 0.95);
        } finally {
            retriever.release();
        }
    }

    private JSONObject request(File video, long startTimeMs, boolean stream) throws Exception {
        return new JSONObject()
            .put("video", video.getPath())
            .put("startTimeMs", startTimeMs)
            .put("stream", stream)
            .put("points", new JSONArray().put(new JSONObject().put("x", 0.5).put("y", 0.2)));
    }

    private String add(JSONObject options) throws Exception {
        return jobs.add(TrackRequest.parse(options, (video) -> VideoFile.durationMs(context(), video)));
    }

    private String state(String id) throws Exception {
        return jobs.job(id).getString("state");
    }

    private void waitFor(String id, String state) throws Exception {
        long until = System.currentTimeMillis() + 120_000;
        while (!state.equals(state(id)) && System.currentTimeMillis() < until) Thread.sleep(50);
        assertEquals(state, state(id));
    }

    private static List<String> files(String id) {
        List<String> names = new ArrayList<>();
        File[] all = new File(context().getCacheDir(), "video-object-tracking").listFiles();
        if (all != null) for (File file : all) if (file.getName().startsWith(id)) names.add(file.getName().substring(id.length()));
        return names;
    }

    @Test
    public void aStreamedTrackIsDoneWithTheRowsItSentAndOutlivesThePluginUntilReleased() throws Exception {
        String id = add(request(landscape, 1000, true));
        assertEquals(36, id.length());
        waitFor(id, "done");
        JSONObject job = jobs.job(id);
        assertEquals(1, job.getDouble("progress"), 0);
        JSONObject path = job.getJSONObject("path");
        assertEquals(1000, path.getDouble("startTimeMs"), 0.05);
        JSONArray rows = path.getJSONArray("rows");
        assertEquals(LANDSCAPE.frames, rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            assertEquals(LANDSCAPE.timeUs(i) / 1e3, row.getDouble("timeMs"), 0.05);
            assertEquals("tracked", row.getString("state"));
            double confidence = row.getDouble("confidence");
            assertTrue(confidence > 0 && confidence <= 1);
            assertEquals(1, row.getJSONArray("points").length());
        }

        // Queued, running, forward rows, then backward rows, then done.
        List<String> mine = new ArrayList<>();
        for (String event : new ArrayList<>(events)) if (event.startsWith(id)) mine.add(event.substring(id.length() + 1));
        assertEquals("queued", mine.get(0));
        assertEquals("running", mine.get(1));
        assertEquals("done", mine.get(mine.size() - 1));
        int firstBackward = mine.indexOf("rows 1 backward");
        assertTrue(mine.toString(), firstBackward > mine.indexOf("rows 1 forward"));
        assertFalse(mine.toString(), mine.subList(firstBackward, mine.size()).contains("rows 1 forward"));
        int sent = 0;
        for (String batch : new ArrayList<>(streamed)) sent += new JSONArray(batch).length();
        assertEquals("the path holds the rows that were streamed", rows.length(), sent);

        // Another instance, as after the app's process ends: the job is still done, with the whole path.
        assertEquals(rows.length(), new TrackJobs(context()).job(id).getJSONObject("path").getJSONArray("rows").length());
        assertTrue(files(id).contains(".json"));

        // cancel() on a finished job releases its path.
        jobs.cancel(id);
        assertEquals("unknown", state(id));
        assertFalse(jobs.job(id).has("path"));
        assertFalse(files(id).contains(".json"));
    }

    @Test
    public void aSecondTrackIsQueuedThenRunsAndACancelledOneLeavesNoPath() throws Exception {
        String first = add(request(longClip, 0, false));
        waitFor(first, "running");
        String second = add(request(landscape, 1000, false));
        assertEquals("queued", state(second));
        assertEquals("running", state(first));

        jobs.cancel(first);
        assertEquals("cancelled", state(first));
        assertFalse(jobs.job(first).has("path"));
        waitFor(second, "done");
        // The cancelled job's worker has stopped by now: nothing of a path is left.
        assertEquals("cancelled", state(first));
        assertFalse(files(first).contains(".json"));
        assertFalse(files(first).contains(".json.part"));
        assertTrue(events.contains(first + " cancelled"));
        assertFalse(events.contains(first + " done"));

        jobs.cancel(first);
        assertEquals("unknown", state(first));
        assertEquals("unknown", state("00000000-0000-0000-0000-000000000000"));
        assertEquals("unknown", state("no such job"));
        jobs.cancel("no such job");
    }

    @Test
    public void nothingToFollowFailsAJobWhileItIsQueuedBehindAnother() throws Exception {
        String first = add(request(longClip, 0, false));
        waitFor(first, "running");
        // Every spot of the scene has texture, so a box too thin to follow.
        JSONObject thin = new JSONObject()
            .put("video", landscape.getPath())
            .put("startTimeMs", 500)
            .put("box", new JSONObject().put("x", 0.5).put("y", 0.5).put("width", 0.002).put("height", 0.2));
        String second = add(thin);
        waitFor(second, "failed");
        assertEquals("the first track is still running", "running", state(first));
        JSONObject failure = jobs.job(second).getJSONObject("failure");
        assertEquals("nothing-to-follow", failure.getString("reason"));
        assertEquals("Nothing to follow in the box", failure.getString("message"));
        assertFalse(failure.has("point"));
        assertFalse(jobs.job(second).has("path"));
        assertFalse(files(second).contains(".json"));
        jobs.cancel(first);
    }

    @Test
    public void aFileThatIsNotAVideoFailsTheJob() throws Exception {
        File junk = new File(context().getFilesDir(), "track-test/not-a-video.mp4");
        try (OutputStream os = new FileOutputStream(junk)) {
            os.write("not a video".getBytes(StandardCharsets.UTF_8));
        }
        String id = add(request(junk, 0, false));
        waitFor(id, "failed");
        JSONObject failure = jobs.job(id).getJSONObject("failure");
        assertEquals("unreadable-video", failure.getString("reason"));
        assertTrue(failure.getString("message"), failure.getString("message").startsWith("The device cannot read this file as video"));
        assertFalse(jobs.job(id).has("path"));
        assertFalse(files(id).contains(".json"));
    }
}
