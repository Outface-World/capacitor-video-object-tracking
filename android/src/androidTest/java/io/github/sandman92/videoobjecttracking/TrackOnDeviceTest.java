package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.ActivityManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The tracker on a device or emulator, through the real decoder and WorkManager: rotation, the
 * 2 % bound on encoded files and a job's whole life. {@code npm run test:android:device} runs it.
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

    /** A job's rows arrived, on its worker's thread. */
    private interface OnRows {
        void rows(String id) throws Exception;
    }

    /** What the jobs sent, in order: {@code id state} and {@code id rows run direction count}. */
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    /** Every {@code trackProgress} event, in order: {@code id state}. */
    private final List<String> states = Collections.synchronizedList(new ArrayList<>());
    private final List<String> streamed = Collections.synchronizedList(new ArrayList<>());
    private volatile OnRows onRows;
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
        File[] left = folder().listFiles();
        if (left != null) for (File file : left) assertTrue(file.delete());
        TrackWorker.foregroundAfterSeconds = 60;
        jobs = new TrackJobs(context());
        TrackEvents.listen(
            new TrackEvents.Sink() {
                @Override
                public void progress(String id, String state, double progress, String failureJson) {
                    String event = id + " " + state;
                    states.add(event);
                    if (!"running".equals(state) || !events.contains(event)) events.add(event);
                }

                @Override
                public void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
                    events.add(id + " rows " + run + " " + (forward ? "forward" : "backward"));
                    streamed.add(rowsJson);
                    OnRows then = onRows;
                    try {
                        if (then != null) then.rows(id);
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                }
            }
        );
    }

    @After
    public void stopListening() throws Exception {
        TrackEvents.listen(null);
        TrackWorker.foregroundAfterSeconds = 60;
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

    private static File folder() {
        return new File(context().getNoBackupFilesDir(), TrackWorker.FOLDER);
    }

    /** The job's {@code trackProgress} states in the order they were sent, a run of the same state as one. */
    private List<String> statesOf(String id) {
        List<String> mine = new ArrayList<>();
        for (String event : new ArrayList<>(states)) {
            if (!event.startsWith(id)) continue;
            String state = event.substring(id.length() + 1);
            if (mine.isEmpty() || !mine.get(mine.size() - 1).equals(state)) mine.add(state);
        }
        return mine;
    }

    /** Runs {@code command} as the shell user and returns what it printed. */
    private static String shell(String command) throws Exception {
        ParcelFileDescriptor out = InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command);
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(out)) {
            StringBuilder said = new StringBuilder();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) said.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
            return said.toString();
        }
    }

    private static List<String> files(String id) {
        List<String> names = new ArrayList<>();
        File[] all = folder().listFiles();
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

    @Test
    public void anEndedJobIsKeptOnceWorkManagerHasDroppedItsRecord() throws Exception {
        String done = add(request(landscape, 1000, false));
        waitFor(done, "done");
        String cancelled = add(request(longClip, 0, false));
        waitFor(cancelled, "running");
        jobs.cancel(cancelled);
        // The chain moves on once the cancelled job's worker has stopped: every job is finished for WorkManager then.
        String last = add(request(landscape, 1000, false));
        waitFor(last, "done");
        jobs.cancel(last);

        WorkManager.getInstance(context()).pruneWork().getResult().get();
        assertTrue(WorkManager.getInstance(context()).getWorkInfosByTag(TrackJobs.CHAIN).get().isEmpty());
        TrackJobs later = new TrackJobs(context());
        later.prune();

        JSONObject job = later.job(done);
        assertEquals("done", job.getString("state"));
        assertEquals(LANDSCAPE.frames, job.getJSONObject("path").getJSONArray("rows").length());
        assertEquals("cancelled", later.job(cancelled).getString("state"));
        assertEquals("unknown", later.job(last).getString("state"));
        assertTrue("a released job leaves nothing once WorkManager has dropped it", files(last).isEmpty());

        later.cancel(done);
        later.cancel(cancelled);
        assertEquals("unknown", later.job(done).getString("state"));
        later.prune();
        assertTrue(files(done).isEmpty());
        assertTrue(files(cancelled).isEmpty());
    }

    @Test
    public void nothingOfAJobIsSentAfterCancelled() throws Exception {
        AtomicBoolean once = new AtomicBoolean();
        // Cancel from the worker's own thread between two frames, with its next progress event due.
        onRows = (id) -> {
            if (!once.compareAndSet(false, true)) return;
            Thread.sleep(300);
            jobs.cancel(id);
        };
        String id = add(request(longClip, 0, true));
        waitFor(id, "cancelled");
        // Runs once the cancelled job's worker has stopped.
        String next = add(request(landscape, 1000, false));
        waitFor(next, "done");

        List<String> mine = statesOf(id);
        assertEquals(mine.toString(), "cancelled", mine.get(mine.size() - 1));
        int rowsBefore = 0;
        boolean over = false;
        for (String event : new ArrayList<>(events)) {
            if (event.equals(id + " cancelled")) over = true;
            else if (event.startsWith(id + " rows")) {
                assertFalse("rows after cancelled", over);
                rowsBefore++;
            }
        }
        assertEquals("the batch the cancel came in", 1, rowsBefore);
        assertEquals("cancelled", state(id));
    }

    /**
     * Has JobScheduler stop the running job's worker as it does a job that runs too long. A stop
     * reaches only a run JobScheduler has started its own job for, which it does late for a run
     * that follows a stop, so that job is started by hand first.
     */
    private boolean stoppedBySystem(String id) throws Exception {
        long until = System.currentTimeMillis() + 60_000;
        while (!"running".equals(state(id)) && System.currentTimeMillis() < until) Thread.sleep(50);
        assertEquals("running", state(id));
        JobScheduler scheduler = context().getSystemService(JobScheduler.class);
        // WorkManager schedules in its own namespace from Android 14, and in none before.
        String namespace = "";
        if (Build.VERSION.SDK_INT >= 34) {
            scheduler = scheduler.forNamespace("androidx.work.systemjobscheduler");
            namespace = "-n androidx.work.systemjobscheduler ";
        }
        String app = context().getPackageName();
        until = System.currentTimeMillis() + 30_000;
        while ("running".equals(state(id)) && System.currentTimeMillis() < until) {
            for (JobInfo job : scheduler.getAllPendingJobs()) shell("cmd jobscheduler run -f " + namespace + app + " " + job.getId());
            shell("cmd jobscheduler timeout " + namespace + app);
            Thread.sleep(250);
        }
        return !"running".equals(state(id));
    }

    @Test
    public void aTrackTheSystemStopsThreeTimesFailsAndStaysFailed() throws Exception {
        String id = add(request(longClip, 0, true));
        for (int stop = 1; stop <= TrackWorker.MAX_ATTEMPTS; stop++) {
            assertTrue("stop " + stop, stoppedBySystem(id));
            if (stop < TrackWorker.MAX_ATTEMPTS) assertEquals("queued", state(id));
        }
        assertEquals("failed", state(id));
        JSONObject failure = jobs.job(id).getJSONObject("failure");
        assertEquals("failed", failure.getString("reason"));
        assertEquals("The system stopped the track 3 times", failure.getString("message"));

        // WorkManager starts a stopped worker once more whatever it returned: that run finds the job failed.
        long until = System.currentTimeMillis() + 90_000;
        while (workState(id) != WorkInfo.State.SUCCEEDED && System.currentTimeMillis() < until) Thread.sleep(200);
        assertEquals(WorkInfo.State.SUCCEEDED, workState(id));
        assertEquals("failed", state(id));
        assertEquals(Arrays.asList("queued", "running", "queued", "running", "queued", "running", "failed"), statesOf(id));
        for (String event : new ArrayList<>(events)) assertFalse(event, event.startsWith(id + " rows 4"));
        assertFalse(files(id).contains(".json"));
    }

    private static WorkInfo.State workState(String id) throws Exception {
        List<WorkInfo> infos = WorkManager.getInstance(context())
            .getWorkInfosByTag("video-object-tracking-job:" + id)
            .get();
        return infos.isEmpty() ? null : infos.get(0).getState();
    }

    private static boolean foreground() {
        ActivityManager manager = context().getSystemService(ActivityManager.class);
        for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (service.foreground && service.service.getClassName().equals("androidx.work.impl.foreground.SystemForegroundService")) {
                return true;
            }
        }
        return false;
    }

    private static void waitForForeground(boolean wanted) throws Exception {
        long until = System.currentTimeMillis() + 20_000;
        while (foreground() != wanted && System.currentTimeMillis() < until) Thread.sleep(50);
        assertEquals(wanted, foreground());
    }

    @Test
    public void aTrackOverTheLimitRunsAsAForegroundServiceUntilItEnds() throws Exception {
        // The long clip is 20 s and the other 3 s.
        TrackWorker.foregroundAfterSeconds = 5;
        String shortOne = add(request(landscape, 1000, false));
        waitFor(shortOne, "done");
        assertFalse("a track under the limit", foreground());

        String longOne = add(request(longClip, 0, false));
        waitFor(longOne, "running");
        waitForForeground(true);
        assertEquals("running", state(longOne));
        jobs.cancel(longOne);
        waitForForeground(false);
    }

    @Test
    public void aJobWhoseVideoTheAppCanNoLongerOpenAfterItsProcessEndedIsDropped() throws Exception {
        // A provider no app reads without a permission the tests do not hold.
        String refused = "content://com.android.contacts/contacts";
        assertTrue(VideoFile.accessEnded(context(), refused));
        assertFalse(VideoFile.accessEnded(context(), landscape.getPath()));
        TrackRequest request = TrackRequest.parse(request(landscape, 1000, false).put("video", refused), (video) -> 3000.0);

        String outlived = jobs.add(request, "the process before this one");
        waitFor(outlived, "unknown");
        assertEquals(Arrays.asList("queued", "unknown"), statesOf(outlived));
        assertFalse(jobs.job(outlived).has("failure"));

        // In the process that took the request, the same video fails the job.
        String here = jobs.add(request);
        waitFor(here, "failed");
        assertEquals("unreadable-video", jobs.job(here).getJSONObject("failure").getString("reason"));
    }
}
