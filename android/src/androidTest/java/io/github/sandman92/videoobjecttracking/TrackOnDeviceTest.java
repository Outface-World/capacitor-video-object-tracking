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
import android.util.Log;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

    /** The process a job names when the one that took its request has ended. */
    private static final String EARLIER_PROCESS = "the process before this one";

    /**
     * How long a test waits before it has the system stop a run it holds, from the runner
     * argument {@code stopDelayMs}. 12000 puts every such stop after WorkManager's wait for
     * the next start, which then comes at once.
     */
    private static final long STOP_DELAY_MS = Long.parseLong(InstrumentationRegistry.getArguments().getString("stopDelayMs", "0"));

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

    /**
     * A batch of a job's rows arrived: {@code soFar} rows of run {@code run} by now. Called on the
     * worker's thread with {@link TrackEvents#ORDER} held, so the test's own thread must not read
     * or change a job while one of these waits for it.
     */
    private interface OnRows {
        void rows(String id, int run, int soFar) throws Exception;
    }

    /** What the jobs sent, in order: {@code id state} and {@code id rows run direction}. */
    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> streamed = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Integer> rowsSoFar = new ConcurrentHashMap<>();
    /** Thrown by {@link #onRows} on a worker's thread, where the worker would take it for its own failure. */
    private final AtomicReference<Throwable> sinkError = new AtomicReference<>();
    /** A worker waits in {@link #heldUntilTheSystemStops}. */
    private final Semaphore atHold = new Semaphore(0);
    /** Every job the test asked for. */
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    private volatile OnRows onRows;
    private TrackJobs jobs;

    private static Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @BeforeClass
    public static void writeTheClips() throws Exception {
        Log.i(TrackWorker.TAG, "device tests: the stop of a held run is delayed " + STOP_DELAY_MS + " ms");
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
        TestVideos.reset();
        jobs = new TrackJobs(context());
        TrackEvents.listen(
            new TrackEvents.Sink() {
                @Override
                public void progress(String id, String state, double progress, String failureJson, String findAgainJson) {
                    sent.add(id + " " + state);
                }

                @Override
                public void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
                    sent.add(id + " rows " + run + " " + (forward ? "forward" : "backward"));
                    streamed.add(rowsJson);
                    OnRows then = onRows;
                    try {
                        int soFar = rowsSoFar.merge(id + " " + run, new JSONArray(rowsJson).length(), Integer::sum);
                        if (then != null) then.rows(id, run, soFar);
                    } catch (Throwable error) {
                        sinkError.compareAndSet(null, error);
                    }
                }
            }
        );
    }

    /**
     * Ends every job the test asked for and waits for its worker to return, so no worker of this
     * test is still at a frame when the next test clears the jobs' folder.
     */
    @After
    public void endTheJobs() throws Exception {
        onRows = null;
        TestVideos.reset();
        // The latest run of a job to start is the only one that may return without a record of the job's end.
        for (String id : new ArrayList<>(asked)) {
            JSONObject failure = jobs.job(id).optJSONObject("failure");
            if (failure != null && "The job's record is no longer kept".equals(failure.optString("message"))) {
                sinkError.compareAndSet(null, new AssertionError("a run of " + id + " returned with nothing recorded: " + sentOf(id)));
            }
        }
        for (String id : new ArrayList<>(asked)) jobs.cancel(id);
        long until = System.currentTimeMillis() + 60_000;
        for (String id : new ArrayList<>(asked)) {
            while (!finished(workState(id)) && System.currentTimeMillis() < until) Thread.sleep(50);
            assertTrue("the worker of " + id + " has returned", finished(workState(id)));
        }
        TrackEvents.listen(null);
        TrackWorker.foregroundAfterSeconds = 60;
        jobs.close();
        WorkManager.getInstance(context()).cancelUniqueWork(TrackJobs.CHAIN).getResult().get();
        if (sinkError.get() != null) throw new AssertionError(sinkError.get());
    }

    private static boolean finished(WorkInfo.State state) {
        return state == null || state.isFinished();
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
        return add(options, TrackEvents.PROCESS);
    }

    /** Asks for a track as the process named {@code process} took the request. */
    private String add(JSONObject options, String process) throws Exception {
        String id = jobs.add(TrackRequest.parse(options, (video) -> VideoFile.durationMs(context(), video)), process);
        asked.add(id);
        return id;
    }

    private String state(String id) throws Exception {
        return jobs.job(id).getString("state");
    }

    /** Waits for what the plugin's files or WorkManager's record come to say: a worker records on its own thread. */
    private void waitFor(String id, String state) throws Exception {
        long until = System.currentTimeMillis() + 120_000;
        while (!state.equals(state(id)) && System.currentTimeMillis() < until) Thread.sleep(50);
        assertEquals(state, state(id));
    }

    /** WorkManager's record of the job, or null once it has dropped it. */
    private static WorkInfo work(String id) throws Exception {
        List<WorkInfo> infos = WorkManager.getInstance(context())
            .getWorkInfosByTag("video-object-tracking-job:" + id)
            .get();
        return infos.isEmpty() ? null : infos.get(0);
    }

    private static WorkInfo.State workState(String id) throws Exception {
        WorkInfo work = work(id);
        return work == null ? null : work.getState();
    }

    /** Whether WorkManager's record says run {@code run} of the job is the one running. */
    private static boolean runs(String id, int run) throws Exception {
        WorkInfo work = work(id);
        return work != null && work.getState() == WorkInfo.State.RUNNING && work.getRunAttemptCount() == run;
    }

    /** Waits for WorkManager's own record of the job, which it writes after the worker has returned or been stopped. */
    private static void waitForWork(String id, WorkInfo.State state) throws Exception {
        long until = System.currentTimeMillis() + 120_000;
        while (workState(id) != state && System.currentTimeMillis() < until) Thread.sleep(50);
        assertEquals(state, workState(id));
    }

    private static File folder() {
        return new File(context().getNoBackupFilesDir(), TrackWorker.FOLDER);
    }

    /** Everything the job sent, in order, without its id. */
    private List<String> sentOf(String id) {
        List<String> mine = new ArrayList<>();
        for (String event : new ArrayList<>(sent)) if (event.startsWith(id)) mine.add(event.substring(id.length() + 1));
        return mine;
    }

    /** The job's {@code trackProgress} states in the order they were sent, a run of the same state as one. */
    private List<String> statesOf(String id) {
        List<String> mine = new ArrayList<>();
        for (String event : sentOf(id)) {
            if (event.startsWith("rows ")) continue;
            if (mine.isEmpty() || !mine.get(mine.size() - 1).equals(event)) mine.add(event);
        }
        return mine;
    }

    /** How many batches of rows run {@code run} of the job sent. */
    private int batchesOf(String id, int run) {
        int batches = 0;
        for (String event : sentOf(id)) if (event.startsWith("rows " + run + " ")) batches++;
        return batches;
    }

    private void waitForBatches(String id, int run, int batches) throws Exception {
        long until = System.currentTimeMillis() + 120_000;
        while (batchesOf(id, run) < batches && System.currentTimeMillis() < until) Thread.sleep(50);
        assertTrue("run " + run + " sends rows: " + sentOf(id), batchesOf(id, run) >= batches);
    }

    /** How many rows run {@code run} of the job sent. */
    private int rowsOf(String id, int run) {
        Integer rows = rowsSoFar.get(id + " " + run);
        return rows == null ? 0 : rows;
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
        List<String> mine = sentOf(id);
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
        assertTrue(sentOf(first).contains("cancelled"));
        assertFalse(sentOf(first).contains("done"));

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
        // WorkManager prunes only what its own record says has finished, and writes that after the worker returns.
        waitForWork(last, WorkInfo.State.SUCCEEDED);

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
        onRows = (id, run, soFar) -> {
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
        List<String> all = sentOf(id);
        assertEquals("nothing after cancelled: " + all, "cancelled", all.get(all.size() - 1));
        assertEquals("the batch the cancel came in", 1, batchesOf(id, 1));
        assertEquals("cancelled", state(id));
    }

    /**
     * Has JobScheduler stop the job's running worker once, as it does a job that runs too long.
     * Reads WorkManager's record only: a held worker holds {@link TrackEvents#ORDER}. Follows the
     * run it counts: WorkManager starts the next run at once when its wait is already over.
     */
    private static void stopBySystem(String id) throws Exception {
        waitForWork(id, WorkInfo.State.RUNNING);
        int run = work(id).getRunAttemptCount();
        JobScheduler scheduler = context().getSystemService(JobScheduler.class);
        // WorkManager schedules in its own namespace from Android 14, and in none before.
        String namespace = "";
        if (Build.VERSION.SDK_INT >= 34) {
            scheduler = scheduler.forNamespace("androidx.work.systemjobscheduler");
            namespace = "-n androidx.work.systemjobscheduler ";
        }
        String app = context().getPackageName();
        long until = System.currentTimeMillis() + 90_000;
        long started = 0;
        while (runs(id, run) && System.currentTimeMillis() < until) {
            // A stop reaches only a run JobScheduler has started its own job for, which it does late for a
            // run that follows a stop. Started by hand, with the count reset first: JobScheduler starts 20
            // jobs of an app a minute, by hand included.
            if (System.currentTimeMillis() - started > 10_000) {
                shell("cmd jobscheduler reset-execution-quota " + app);
                for (JobInfo job : scheduler.getAllPendingJobs()) shell("cmd jobscheduler run -f " + namespace + app + " " + job.getId());
                started = System.currentTimeMillis();
            }
            shell("cmd jobscheduler timeout " + namespace + app);
            for (int i = 0; i < 10 && runs(id, run); i++) Thread.sleep(50);
        }
        assertFalse("the system stopped run " + run, runs(id, run));
    }

    /**
     * For {@link #onRows}: keeps run {@code run} of the job where it is, between two frames,
     * until the system has stopped it, and says whether it did. What the caller reads next is
     * what the plugin answers between a stop and the stopped worker's next frame.
     */
    private boolean heldUntilTheSystemStops(String id, int run) throws Exception {
        atHold.release();
        long until = System.currentTimeMillis() + 120_000;
        while (runs(id, run) && System.currentTimeMillis() < until) Thread.sleep(20);
        return !runs(id, run);
    }

    /**
     * What {@code getJob()} may answer between a stop and the stopped worker's next frame: no end.
     * {@code running} where WorkManager's wait was over and it has started the next run already.
     */
    private static void assertNotEnded(String state) {
        assertTrue(state, Arrays.asList("queued", "running").contains(state));
    }

    /**
     * The job's events are those of three runs, then {@code failed}, and nothing of a fourth.
     * A stopped run sends {@code queued} unless the next run had begun by its next frame.
     */
    private void assertThreeRunsThenFailed(String id) {
        String states = String.join(",", statesOf(id));
        assertTrue(states, states.matches("queued,running(,queued,running){0,2},failed"));
        assertEquals(sentOf(id).toString(), 0, batchesOf(id, 4));
    }

    /** Has the system stop a run the test holds where it is, after {@link #STOP_DELAY_MS}. */
    private static void stopHeld(String id) throws Exception {
        Thread.sleep(STOP_DELAY_MS);
        stopBySystem(id);
    }

    /** Stops the run a worker waits in {@link #heldUntilTheSystemStops} for. */
    private void stopTheHeldRun(String id) throws Exception {
        assertTrue("a run reached its rows", atHold.tryAcquire(90, TimeUnit.SECONDS));
        stopHeld(id);
    }

    /**
     * Holds runs 1 to {@code last} of the first job to send rows, each at its first rows from now,
     * until the system stops it: a run stopped there has opened its video and cannot end first.
     * Called after the test's last {@code add}, which waits for {@link TrackEvents#ORDER}.
     */
    private void holdTheFirstRowsOfRunsUpTo(int last) {
        AtomicReference<String> job = new AtomicReference<>();
        Set<Integer> held = ConcurrentHashMap.newKeySet();
        onRows = (id, run, soFar) -> {
            job.compareAndSet(null, id);
            if (id.equals(job.get()) && run <= last && held.add(run)) heldUntilTheSystemStops(id, run);
        };
    }

    /** Waits for a run to reach an open {@link TestVideos#hold} keeps waiting. */
    private static void waitForAHeldOpen(String what) throws Exception {
        assertTrue(what, TestVideos.waiting.tryAcquire(120, TimeUnit.SECONDS));
    }

    @Test
    public void aTrackTheSystemStopsThreeTimesFailsAndStaysFailed() throws Exception {
        // What getJob() answers between each stop and the stopped worker's next frame.
        List<String> betweenStopAndRecord = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean armed = new AtomicBoolean();
        onRows = (id, run, soFar) -> {
            // Once in each run, at the first rows after both tracks are asked for.
            if (!armed.get() || betweenStopAndRecord.size() >= run) return;
            betweenStopAndRecord.add(heldUntilTheSystemStops(id, run) ? state(id) : "not stopped");
        };
        String id = add(request(longClip, 0, true));
        String behind = add(request(landscape, 1000, false));
        armed.set(true);
        for (int stop = 1; stop <= TrackWorker.MAX_ATTEMPTS; stop++) stopTheHeldRun(id);
        // The worker records the third stop at its next frame, not when WorkManager's record changes.
        waitFor(id, "failed");
        assertNotEnded(betweenStopAndRecord.get(0));
        assertNotEnded(betweenStopAndRecord.get(1));
        // After the last stop, the start WorkManager makes next may have recorded the failure first.
        if (!"failed".equals(betweenStopAndRecord.get(2))) assertNotEnded(betweenStopAndRecord.get(2));
        JSONObject failure = jobs.job(id).getJSONObject("failure");
        assertEquals("failed", failure.getString("reason"));
        assertEquals("The system stopped the track 3 times", failure.getString("message"));

        // WorkManager starts a stopped worker once more whatever it returned: that run finds the job failed.
        waitForWork(id, WorkInfo.State.SUCCEEDED);
        // The chain is not held: the track asked for behind it runs.
        waitFor(behind, "done");
        assertEquals("failed", state(id));
        assertThreeRunsThenFailed(id);
        for (int run = 1; run <= TrackWorker.MAX_ATTEMPTS; run++) assertTrue("run " + run + " sent rows", batchesOf(id, run) >= 1);
        assertFalse(files(id).contains(".json"));
    }

    @Test
    public void aCancelBetweenASystemStopAndTheWorkersRecordLeavesTheJobCancelled() throws Exception {
        AtomicBoolean once = new AtomicBoolean();
        AtomicReference<String> beforeTheCancel = new AtomicReference<>("not stopped");
        onRows = (id, run, soFar) -> {
            if (!once.compareAndSet(false, true) || !heldUntilTheSystemStops(id, run)) return;
            beforeTheCancel.set(state(id));
            jobs.cancel(id);
        };
        String id = add(request(longClip, 0, true));
        stopTheHeldRun(id);
        waitFor(id, "cancelled");
        assertNotEnded(beforeTheCancel.get());
        // Runs once WorkManager has started the stopped worker again and it has returned.
        String next = add(request(landscape, 1000, false));
        waitFor(next, "done");

        assertEquals("cancelled", state(id));
        assertEquals(Arrays.asList("queued", "running", "cancelled"), statesOf(id));
        List<String> all = sentOf(id);
        assertEquals("nothing after cancelled: " + all, "cancelled", all.get(all.size() - 1));
        assertEquals(all.toString(), 0, batchesOf(id, 2));
        assertTrue(files(id).toString(), Collections.singletonList(".end").equals(files(id)));
    }

    @Test
    public void aTrackTheSystemStopsAsItEndsIsDoneWithItsWholePath() throws Exception {
        AtomicBoolean once = new AtomicBoolean();
        AtomicReference<String> beforeThePath = new AtomicReference<>("not stopped");
        onRows = (id, run, soFar) -> {
            // The last rows of a track that also goes back are handed over after its last check for a stop.
            if (soFar < LANDSCAPE.frames || !once.compareAndSet(false, true)) return;
            if (heldUntilTheSystemStops(id, run)) beforeThePath.set(state(id));
        };
        // From frame 15 of 90: 75 rows forwards, then 15 backwards, the last 5 on their own.
        String id = add(request(landscape, 500, true));
        stopTheHeldRun(id);
        waitFor(id, "done");
        assertNotEnded(beforeThePath.get());
        assertEquals(LANDSCAPE.frames, jobs.job(id).getJSONObject("path").getJSONArray("rows").length());

        // WorkManager drops the stopped run's result and starts the worker again: that run finds the path.
        waitForWork(id, WorkInfo.State.SUCCEEDED);
        assertEquals("done", state(id));
        assertEquals(Arrays.asList("queued", "running", "done"), statesOf(id));
        int rows = 0;
        for (String batch : new ArrayList<>(streamed)) rows += new JSONArray(batch).length();
        // Where the next run had begun before the path was kept, it tracked the range again.
        assertEquals("each run sends each row once", LANDSCAPE.frames * (batchesOf(id, 2) == 0 ? 1 : 2), rows);
    }

    /** The test app's own provider, serving {@code file}: a {@code content://} video the test can keep closed. */
    private JSONObject contentRequest(File file, long startTimeMs, boolean stream) throws Exception {
        TestVideos.file = file;
        return request(file, startTimeMs, stream).put("video", TestVideos.uri(context()));
    }

    /**
     * Run {@code stopped} is kept opening its video, as with a provider slow to answer, and is
     * stopped there. The next run tracks to the end with it still where it was.
     */
    private void theRunAfterOneStoppedOpeningItsVideoSpeaksAlone(int stopped) throws Exception {
        TestVideos.hold("TrackWorker", stopped);
        String id = add(contentRequest(longClip, 0, true));
        holdTheFirstRowsOfRunsUpTo(stopped - 1);
        for (int run = 1; run < stopped; run++) stopTheHeldRun(id);
        waitForAHeldOpen("run " + stopped + " opens its video");
        stopHeld(id);
        // WorkManager starts the next run after its wait, with the stopped one still where it was.
        waitForBatches(id, stopped + 1, 3);
        TestVideos.release();
        waitFor(id, "done");
        waitForWork(id, WorkInfo.State.SUCCEEDED);

        // The held run said nothing once the next had started: no `queued` among that run's events.
        String states = String.join(",", statesOf(id));
        assertTrue(states, states.matches("queued,running(,queued,running){0," + (stopped - 1) + "},done"));
        assertEquals(0, batchesOf(id, stopped));
        int rows = jobs.job(id).getJSONObject("path").getJSONArray("rows").length();
        assertEquals("the path holds the rows of the run that ended the job", rows, rowsOf(id, stopped + 1));
    }

    @Test
    public void aRunStartedWhileTheStoppedOneIsStillAtAFrameSpeaksAlone() throws Exception {
        theRunAfterOneStoppedOpeningItsVideoSpeaksAlone(1);
    }

    @Test
    public void aThirdRunStartedWhileTheStoppedSecondIsStillAtAFrameSpeaksAlone() throws Exception {
        theRunAfterOneStoppedOpeningItsVideoSpeaksAlone(2);
    }

    @Test
    public void aStartAfterTheLastRunWasStoppedAndIsStillAtAFrameFailsTheJob() throws Exception {
        // Run 3 is kept opening its video.
        TestVideos.hold("TrackWorker", TrackWorker.MAX_ATTEMPTS);
        String id = add(contentRequest(longClip, 0, true));
        String behind = add(request(landscape, 1000, false));
        // A run stopped before it begins opens no video, and the hold counts the opens.
        holdTheFirstRowsOfRunsUpTo(TrackWorker.MAX_ATTEMPTS - 1);
        for (int run = 1; run < TrackWorker.MAX_ATTEMPTS; run++) stopTheHeldRun(id);
        waitForAHeldOpen("run 3 opens its video");
        stopHeld(id);
        // Run 3 cannot say it was stopped. The start WorkManager makes next says it.
        waitFor(id, "failed");
        assertEquals("The system stopped the track 3 times", jobs.job(id).getJSONObject("failure").getString("message"));
        waitForWork(id, WorkInfo.State.SUCCEEDED);
        TestVideos.release();
        // By now run 3 has reached its next check for a stop.
        waitFor(behind, "done");

        assertEquals("failed", state(id));
        assertThreeRunsThenFailed(id);
        assertFalse(files(id).contains(".json"));
    }

    @Test
    public void aTrackCancelledWhileQueuedNeverRuns() throws Exception {
        String first = add(request(longClip, 0, false));
        waitFor(first, "running");
        String second = add(request(landscape, 1000, true));
        assertEquals("queued", state(second));
        jobs.cancel(second);
        assertEquals("cancelled", state(second));
        String third = add(request(landscape, 1000, false));
        jobs.cancel(first);
        // The chain passes the cancelled job's worker, which returns at its turn.
        waitFor(third, "done");
        waitForWork(second, WorkInfo.State.SUCCEEDED);

        assertEquals("cancelled", state(second));
        assertEquals(Arrays.asList("queued", "cancelled"), sentOf(second));
        assertTrue(files(second).toString(), Collections.singletonList(".end").equals(files(second)));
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

        String outlived = jobs.add(request, EARLIER_PROCESS);
        asked.add(outlived);
        waitFor(outlived, "unknown");
        assertEquals(Arrays.asList("queued", "unknown"), sentOf(outlived));
        assertFalse(jobs.job(outlived).has("failure"));

        // In the process that took the request, the same video fails the job.
        String here = jobs.add(request);
        asked.add(here);
        waitFor(here, "failed");
        assertEquals("unreadable-video", jobs.job(here).getJSONObject("failure").getString("reason"));
    }

    @Test
    public void aJobThatOutlivedItsProcessRunsAgain() throws Exception {
        String byPath = add(request(landscape, 1000, false), EARLIER_PROCESS);
        waitFor(byPath, "done");
        assertEquals(LANDSCAPE.frames, jobs.job(byPath).getJSONObject("path").getJSONArray("rows").length());
        assertEquals(Arrays.asList("queued", "running", "done"), statesOf(byPath));

        // A content URI its provider still opens for the app.
        String byUri = add(contentRequest(landscape, 1000, false), EARLIER_PROCESS);
        waitFor(byUri, "done");
        assertEquals(LANDSCAPE.frames, jobs.job(byUri).getJSONObject("path").getJSONArray("rows").length());
        assertEquals(Arrays.asList("queued", "running", "done"), statesOf(byUri));
    }

    /** {@code edge.mp4} of {@code test-fixtures/sphere}, from the test APK's assets, and its truth. */
    private static File edgeClip() throws Exception {
        File file = new File(context().getFilesDir(), "track-test/edge.mp4");
        try (
            InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("edge.mp4");
            OutputStream out = new FileOutputStream(file)
        ) {
            byte[] chunk = new byte[64 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        }
        return file;
    }

    @Test
    public void anEquirectangularJobKeepsItsProjectionInThisProcessAndOnceItsProcessEnded() throws Exception {
        File edge = edgeClip();
        // The card across the left and right edges on frame 45.
        JSONObject options = new JSONObject()
            .put("video", edge.getPath())
            .put("startTimeMs", 1500)
            .put("projection", "equirectangular")
            .put("box", new JSONObject().put("x", 0.95).put("y", 0.4).put("width", 0.1).put("height", 0.2));
        for (String process : new String[] { TrackEvents.PROCESS, EARLIER_PROCESS }) {
            String id = jobs.add(
                TrackRequest.parse(
                    options,
                    (video) -> VideoFile.durationMs(context(), video),
                    (video) -> VideoFile.shownSize(context(), video)
                ),
                process
            );
            asked.add(id);
            waitFor(id, "done");
            JSONArray rows = jobs.job(id).getJSONObject("path").getJSONArray("rows");
            assertEquals(process, 91, rows.length());
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                assertEquals(process + " row " + i, "tracked", row.getString("state"));
                assertTrue(process + " row " + i + ": " + row, row.has("yaw") && row.has("pitch") && row.has("fieldOfView"));
            }
            JSONObject across = rows.getJSONObject(45).getJSONObject("box");
            assertTrue(process + ": " + across, across.getDouble("x") + across.getDouble("width") > 1);
        }
    }

    @Test
    public void aProviderSlowToOpenHoldsUpNoCall() throws Exception {
        // The provider keeps the worker's question about its access waiting, then refuses.
        TestVideos.hold("VideoFile.accessEnded", 1);
        TestVideos.refuses = true;
        TestVideos.file = landscape;
        TrackRequest request = TrackRequest.parse(
            request(landscape, 1000, false).put("video", TestVideos.uri(context())),
            (video) -> 3000.0
        );
        String id = jobs.add(request, EARLIER_PROCESS);
        asked.add(id);
        assertTrue("the worker asks the provider", TestVideos.waiting.tryAcquire(60, TimeUnit.SECONDS));

        // getJob(), track() and cancel() each answer while the provider is still asked.
        ExecutorService plugin = Executors.newSingleThreadExecutor();
        String other;
        try {
            assertEquals("running", plugin.submit(() -> state(id)).get(10, TimeUnit.SECONDS));
            other = plugin.submit(() -> add(request(landscape, 1000, false))).get(10, TimeUnit.SECONDS);
            plugin
                .submit(() -> {
                    jobs.cancel(id);
                    return null;
                })
                .get(10, TimeUnit.SECONDS);
            assertEquals("cancelled", plugin.submit(() -> state(id)).get(10, TimeUnit.SECONDS));
        } finally {
            plugin.shutdownNow();
        }

        // The provider answers that the access is gone. The cancel stands, and no `unknown` follows it.
        TestVideos.release();
        waitFor(other, "done");
        waitForWork(id, WorkInfo.State.SUCCEEDED);
        assertEquals("cancelled", state(id));
        assertEquals(Arrays.asList("queued", "cancelled"), sentOf(id));
    }

    /**
     * Asks for a track of the tests' own {@code content://} video as an earlier process took the
     * request, so each run asks the provider about its access before it begins.
     */
    private String addAsAnEarlierProcessDid(File file) throws Exception {
        return add(contentRequest(file, 0, true), EARLIER_PROCESS);
    }

    /** The job ended {@code done} by run {@code by}, whose rows are its path, and WorkManager's record agrees. */
    private void assertDoneBy(String id, int by) throws Exception {
        waitFor(id, "done");
        waitForWork(id, WorkInfo.State.SUCCEEDED);
        assertEquals("done", state(id));
        List<String> all = sentOf(id);
        assertEquals("nothing after done: " + all, "done", all.get(all.size() - 1));
        int rows = jobs.job(id).getJSONObject("path").getJSONArray("rows").length();
        assertEquals("the path holds the rows of run " + by, rows, rowsOf(id, by));
    }

    @Test
    public void aRunStoppedWhileTheProviderIsAskedLeavesTheNextRunItsJob() throws Exception {
        TestVideos.hold("VideoFile.accessEnded", 1);
        String id = addAsAnEarlierProcessDid(longClip);
        waitForAHeldOpen("run 1 asks the provider");
        stopHeld(id);
        // Run 2 tracks with run 1 still at the provider.
        waitForBatches(id, 2, 3);
        TestVideos.release();
        // Run 1 leaves the provider with run 2 some frames further on.
        waitForBatches(id, 2, batchesOf(id, 2) + 3);

        assertDoneBy(id, 2);
        assertEquals(Arrays.asList("queued", "running", "done"), statesOf(id));
        assertEquals(0, batchesOf(id, 1));
    }

    @Test
    public void aStoppedSecondRunLeavingTheProviderDoesNotFailAThirdThatRuns() throws Exception {
        TestVideos.hold("VideoFile.accessEnded", 2);
        String id = addAsAnEarlierProcessDid(longClip);
        holdTheFirstRowsOfRunsUpTo(1);
        stopTheHeldRun(id);
        waitForAHeldOpen("run 2 asks the provider");
        stopHeld(id);
        // Run 3 tracks with run 2 still at the provider.
        waitForBatches(id, 3, 3);
        TestVideos.release();
        waitForBatches(id, 3, batchesOf(id, 3) + 3);

        assertDoneBy(id, 3);
        // Run 1 sent `queued` unless run 2 had started by its next frame. Run 2 sent nothing.
        String states = String.join(",", statesOf(id));
        assertTrue(states, states.matches("queued,running(,queued,running)?,done"));
        assertEquals(0, batchesOf(id, 2));
    }

    @Test
    public void aThirdRunStoppedWhileTheProviderIsAskedFailsTheJob() throws Exception {
        TestVideos.hold("VideoFile.accessEnded", TrackWorker.MAX_ATTEMPTS);
        String id = addAsAnEarlierProcessDid(longClip);
        String behind = add(request(landscape, 1000, false));
        holdTheFirstRowsOfRunsUpTo(TrackWorker.MAX_ATTEMPTS - 1);
        for (int run = 1; run < TrackWorker.MAX_ATTEMPTS; run++) stopTheHeldRun(id);
        waitForAHeldOpen("run 3 asks the provider");
        stopHeld(id);
        // Run 3 cannot say it was stopped. The start WorkManager makes next says it, and asks no provider.
        waitFor(id, "failed");
        assertEquals("The system stopped the track 3 times", jobs.job(id).getJSONObject("failure").getString("message"));
        waitForWork(id, WorkInfo.State.SUCCEEDED);
        TestVideos.release();
        // By now run 3 has left the provider and found the job failed.
        waitFor(behind, "done");

        assertEquals("failed", state(id));
        // Run 2 sent `queued` unless run 3 had started by its next frame. Run 3 never began.
        String states = String.join(",", statesOf(id));
        assertTrue(states, states.matches("queued,running(,queued,running)?(,queued)?,failed"));
        assertEquals(sentOf(id).toString(), 0, batchesOf(id, 3) + batchesOf(id, 4));
        assertFalse(files(id).contains(".json"));
    }

    @Test
    public void aRunStoppedWhileTheProviderIsAskedAndAnsweredAtOnceIsQueuedAgain() throws Exception {
        TestVideos.hold("VideoFile.accessEnded", 1);
        String id = addAsAnEarlierProcessDid(longClip);
        waitForAHeldOpen("run 1 asks the provider");
        stopHeld(id);
        TestVideos.release();

        assertDoneBy(id, 2);
        // The stopped run never said `running`: `queued` again before the next run started, nothing after.
        assertEquals(Arrays.asList("queued", "running", "done"), statesOf(id));
        assertEquals(0, batchesOf(id, 1));
    }

    /** Runs 1 and 2 both wait on the provider, run 1 stopped. The provider answers {@code first} first. */
    private void ofTwoRunsAtTheProviderTheLaterSpeaks(int first) throws Exception {
        TestVideos.hold("VideoFile.accessEnded", 1, 2);
        String id = addAsAnEarlierProcessDid(longClip);
        waitForAHeldOpen("run 1 asks the provider");
        stopHeld(id);
        waitForAHeldOpen("run 2 asks the provider");
        TestVideos.release(first);
        // The run answered first is past the provider before the other is answered.
        if (first == 2) waitForBatches(id, 2, 3);
        else Thread.sleep(3000);
        TestVideos.release();

        assertDoneBy(id, 2);
        assertEquals(Arrays.asList("queued", "running", "done"), statesOf(id));
        assertEquals(0, batchesOf(id, 1));
    }

    @Test
    public void ofTwoRunsAtTheProviderTheLaterSpeaksWhenItIsAnsweredFirst() throws Exception {
        ofTwoRunsAtTheProviderTheLaterSpeaks(2);
    }

    @Test
    public void ofTwoRunsAtTheProviderTheLaterSpeaksWhenItIsAnsweredLast() throws Exception {
        ofTwoRunsAtTheProviderTheLaterSpeaks(1);
    }
}
