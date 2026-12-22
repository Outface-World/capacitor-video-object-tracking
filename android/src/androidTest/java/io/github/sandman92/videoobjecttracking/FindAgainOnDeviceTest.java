package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Find-again on a device or emulator with the YOLOX test model, through the real decoder and
 * WorkManager, on the cover clips: the chair lost behind the panel and found again within the
 * bounds asked, both ways; the armchair beside it never taken; the rows and the state streamed;
 * the model unloaded while the track runs; and a job run after its process ended, which loads
 * the model again or carries on without find-again; and on the equirectangular cover clips, the
 * chair found again where it comes out across the left and right edge, and going back, with the
 * armchair across the edge never taken, and such a track run as a foreground service. Skipped when {@code npm run models:fetch} has not put the
 * test model in {@code models/android/}.
 */
@RunWith(AndroidJUnit4.class)
public class FindAgainOnDeviceTest {

    private static final String TAG = "FindAgainOnDeviceTest";
    /** 20 s of known motion: a track that runs while a find-again job waits behind it. */
    private static final KnownMotion LONG = new KnownMotion(320, 180, 600, 30);
    private static File longClip;
    /**
     * A find-again track on an 8 s equirectangular clip, which searches 14 views while the chair is
     * hidden: about 490 s on the phone emulator of a loaded host.
     */
    private static final long SPHERE_WAIT_MS = 1_200_000;

    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> streamed = Collections.synchronizedList(new ArrayList<>());
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    private final List<Models.Loaded> loaded = new ArrayList<>();
    private TrackJobs jobs;

    private static Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @BeforeClass
    public static void writeTheClip() throws Exception {
        longClip = SceneVideo.write(new File(new File(context().getFilesDir(), "find-again-test"), "long.mp4"), LONG, false);
    }

    @Before
    public void startClean() throws Exception {
        WorkManager.getInstance(context()).cancelUniqueWork(TrackJobs.CHAIN).getResult().get();
        WorkManager.getInstance(context()).pruneWork().getResult().get();
        TrackWorker.foregroundAfterSeconds = 60;
        jobs = new TrackJobs(context());
        TrackEvents.listen(
            new TrackEvents.Sink() {
                @Override
                public void progress(String id, String state, double progress, String failureJson, String findAgainJson) {
                    sent.add(id + " " + state + " " + findAgainJson);
                }

                @Override
                public void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
                    streamed.add(id + " " + rowsJson);
                }
            }
        );
    }

    @After
    public void endTheJobs() throws Exception {
        for (String id : new ArrayList<>(asked)) jobs.cancel(id);
        long until = System.currentTimeMillis() + 60_000;
        for (String id : new ArrayList<>(asked)) {
            while (!finished(id) && System.currentTimeMillis() < until) Thread.sleep(50);
        }
        TrackEvents.listen(null);
        jobs.close();
        for (Models.Loaded model : loaded) Models.unload(model.id, () -> {});
        WorkManager.getInstance(context()).cancelUniqueWork(TrackJobs.CHAIN).getResult().get();
    }

    private static boolean finished(String id) throws Exception {
        List<WorkInfo> infos = WorkManager.getInstance(context())
            .getWorkInfosByTag("video-object-tracking-job:" + id)
            .get();
        return infos.isEmpty() || infos.get(0).getState().isFinished();
    }

    private boolean hasAsset(String name) {
        try (InputStream in = context().getAssets().open(name)) {
            return in.read() >= 0;
        } catch (IOException missing) {
            return false;
        }
    }

    private File copy(String asset, String name) throws IOException {
        File file = new File(context().getCacheDir(), name);
        try (InputStream in = context().getAssets().open(asset); OutputStream out = new FileOutputStream(file)) {
            byte[] chunk = new byte[64 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        }
        return file;
    }

    private JSONObject asset(String name) throws Exception {
        try (InputStream in = context().getAssets().open(name)) {
            byte[] bytes = new byte[in.available()];
            int read = 0;
            while (read < bytes.length) read += in.read(bytes, read, bytes.length - read);
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private Models.Loaded load(String path) throws Exception {
        Models.Loaded model = Models.load(context(), LoadRequest.parse(new JSONObject().put("path", path)), Models.newThread());
        loaded.add(model);
        return model;
    }

    private Models.Loaded testModel() throws Exception {
        assumeTrue("npm run models:fetch puts the test model in models/android", hasAsset("yolox_nano.tflite"));
        return load("yolox_nano.tflite");
    }

    /** Where the chair is on each frame, and the panel. */
    private static final class Truth {

        final List<float[]> boxes = new ArrayList<>();
        final float[] panel;
        final float[] second;

        Truth(JSONObject json) throws Exception {
            JSONArray frames = json.getJSONArray("frames");
            for (int i = 0; i < frames.length(); i++) boxes.add(box(frames.getJSONObject(i).getJSONObject("box")));
            panel = box(json.getJSONObject("panel"));
            second = json.has("second") ? box(json.getJSONObject("second")) : null;
        }

        static float[] box(JSONObject b) throws Exception {
            return new float[] {
                (float) b.getDouble("x"),
                (float) b.getDouble("y"),
                (float) b.getDouble("width"),
                (float) b.getDouble("height")
            };
        }

        int frame(double timeMs) {
            return (int) Math.min(boxes.size() - 1, Math.round((timeMs * 30) / 1000));
        }

        boolean hidden(int frame) {
            float[] b = boxes.get(frame);
            return b[0] >= panel[0] && b[0] + b[2] <= panel[0] + panel[2];
        }

        boolean clear(int frame) {
            float[] b = boxes.get(frame);
            return b[0] + b[2] <= panel[0] || b[0] >= panel[0] + panel[2];
        }

        static double timeMs(int frame) {
            return (frame * 1000.0) / 30;
        }
    }

    /** Where the chair is on each frame of an equirectangular cover clip, whether the panel hides all of it or none of it, and the armchair. */
    private static final class SphereTruth {

        final List<float[]> boxes = new ArrayList<>();
        final List<Boolean> hidden = new ArrayList<>();
        final List<Boolean> clear = new ArrayList<>();
        final float[] second;

        SphereTruth(JSONObject json) throws Exception {
            JSONArray frames = json.getJSONArray("frames");
            for (int i = 0; i < frames.length(); i++) {
                JSONObject frame = frames.getJSONObject(i);
                boxes.add(Truth.box(frame.getJSONObject("box")));
                hidden.add(frame.getBoolean("hidden"));
                clear.add(frame.getBoolean("clear"));
            }
            second = json.has("second") ? Truth.box(json.getJSONObject("second").getJSONObject("box")) : null;
        }

        int frame(double timeMs) {
            return (int) Math.min(boxes.size() - 1, Math.round((timeMs * 30) / 1000));
        }
    }

    /** Whether the centre of {@code row}'s box lies inside {@code truth}, a turn either way round included. */
    private static boolean centreInsideOnSphere(JSONObject row, float[] truth) throws Exception {
        if (!row.has("box")) return false;
        float[] b = Truth.box(row.getJSONObject("box"));
        float cx = b[0] + b[2] / 2;
        float cy = b[1] + b[3] / 2;
        if (cy < truth[1] || cy > truth[1] + truth[3]) return false;
        for (int turn = -1; turn <= 1; turn++) if (cx + turn >= truth[0] && cx + turn <= truth[0] + truth[2]) return true;
        return false;
    }

    /** The recovered row on the chair with its direction, and a tracked row 1 s on ({@code direction} 1 or -1) still on it. */
    private static void foundOnTheChairOnSphere(JSONArray rows, SphereTruth truth, int direction) throws Exception {
        JSONObject found = first(rows, "recovered");
        double at = found.getDouble("timeMs");
        assertTrue("recovered on the chair: " + found, centreInsideOnSphere(found, truth.boxes.get(truth.frame(at))));
        assertTrue(found.getDouble("confidence") >= FindAgain.DEFAULT_THRESHOLD);
        assertTrue("the recovered row has its direction: " + found, found.has("yaw") && found.has("fieldOfView"));
        double later = at + 1000 * direction;
        JSONObject after = null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (after == null || Math.abs(row.getDouble("timeMs") - later) < Math.abs(after.getDouble("timeMs") - later)) after = row;
        }
        assertNotNull(after);
        assertTrue(Math.abs(after.getDouble("timeMs") - later) < 40);
        assertEquals("tracked", after.getString("state"));
        assertTrue(
            "on the chair 1 s later: " + after,
            centreInsideOnSphere(after, truth.boxes.get(truth.frame(after.getDouble("timeMs"))))
        );
    }

    private JSONObject boxRequest(File video, double startTimeMs, float[] box, String label, String modelId) throws Exception {
        JSONObject place = new JSONObject().put("x", box[0]).put("y", box[1]).put("width", box[2]).put("height", box[3]);
        JSONObject options = new JSONObject()
            .put("video", video.getPath())
            .put("startTimeMs", startTimeMs)
            .put("stream", true)
            .put("findAgain", new JSONObject().put("modelId", modelId));
        if (label == null) options.put("box", place);
        else options.put("subject", new JSONObject().put("label", label).put("box", place));
        return options;
    }

    private String add(JSONObject options) throws Exception {
        TrackRequest request = TrackRequest.parse(
            options,
            (video) -> VideoFile.durationMs(context(), video),
            (video) -> VideoFile.shownSize(context(), video),
            (id) -> Models.get(id) != null
        );
        String id = jobs.add(request);
        asked.add(id);
        return id;
    }

    private void waitFor(String id, String state) throws Exception {
        waitFor(id, state, 300_000);
    }

    private void waitFor(String id, String state, long ms) throws Exception {
        long until = System.currentTimeMillis() + ms;
        while (!state.equals(jobs.job(id).getString("state")) && System.currentTimeMillis() < until) Thread.sleep(50);
        assertEquals(state, jobs.job(id).getString("state"));
    }

    private static List<String> notTracked(JSONArray rows) throws Exception {
        List<String> states = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            String state = rows.getJSONObject(i).getString("state");
            if (!state.equals("tracked")) states.add(state);
        }
        return states;
    }

    private static JSONObject first(JSONArray rows, String state) throws Exception {
        for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("state").equals(state)) return rows.getJSONObject(i);
        throw new AssertionError("no " + state + " row");
    }

    private static boolean centreInside(JSONObject row, float[] truth) throws Exception {
        if (!row.has("box")) return false;
        float[] b = Truth.box(row.getJSONObject("box"));
        float cx = b[0] + b[2] / 2;
        float cy = b[1] + b[3] / 2;
        return cx >= truth[0] && cx <= truth[0] + truth[2] && cy >= truth[1] && cy <= truth[1] + truth[3];
    }

    /** The recovered row on the chair, and a tracked row 1 s on ({@code direction} 1 or -1) still on it. */
    private static void foundOnTheChair(JSONArray rows, Truth truth, int direction) throws Exception {
        JSONObject found = first(rows, "recovered");
        double at = found.getDouble("timeMs");
        assertTrue("recovered on the chair: " + found, centreInside(found, truth.boxes.get(truth.frame(at))));
        assertTrue(found.getDouble("confidence") >= FindAgain.DEFAULT_THRESHOLD);
        double later = at + 1000 * direction;
        JSONObject after = null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (after == null || Math.abs(row.getDouble("timeMs") - later) < Math.abs(after.getDouble("timeMs") - later)) after = row;
        }
        assertNotNull(after);
        assertTrue(Math.abs(after.getDouble("timeMs") - later) < 40);
        assertEquals("tracked", after.getString("state"));
        assertTrue("on the chair 1 s later: " + after, centreInside(after, truth.boxes.get(truth.frame(after.getDouble("timeMs")))));
    }

    private List<String> sentOf(String id) {
        List<String> mine = new ArrayList<>();
        for (String event : new ArrayList<>(sent)) if (event.startsWith(id)) mine.add(event.substring(id.length() + 1));
        return mine;
    }

    @Test
    public void aDrawnBoxIsLostBehindThePanelAndFoundAgainWithTheModelUnloaded() throws Exception {
        Models.Loaded model = testModel();
        Truth truth = new Truth(asset("cover.json"));
        File video = copy("cover.mp4", "cover.mp4");
        String id = add(boxRequest(video, 0, truth.boxes.get(0), null, model.id));
        CountDownLatch unloaded = new CountDownLatch(1);
        assertNotNull(Models.unload(model.id, unloaded::countDown));
        assertTrue("unloadModel resolves while the track runs", unloaded.await(30, TimeUnit.SECONDS));
        assertNull(Models.get(model.id));
        try {
            add(boxRequest(video, 0, truth.boxes.get(0), null, model.id));
            throw new AssertionError("the unloaded id was taken");
        } catch (TrackRequest.Refusal refusal) {
            assertEquals("unknown-model", refusal.code);
        }
        waitFor(id, "done");
        assertTrue("the model is closed once the last track that holds it ends", model.thread.isShutdown());
        JSONObject job = jobs.job(id);
        assertEquals("chair", job.getString("label"));
        assertEquals("{\"on\":true}", job.getJSONObject("findAgain").toString());
        JSONArray rows = job.getJSONObject("path").getJSONArray("rows");
        Log.i(TAG, "cover forwards: lost " + first(rows, "lost") + ", recovered " + first(rows, "recovered"));
        assertEquals(Arrays.asList("lost", "recovered"), notTracked(rows));
        int hidden = -1;
        for (int f = 0; f < truth.boxes.size() && hidden < 0; f++) if (truth.hidden(f)) hidden = f;
        int back = -1;
        for (int f = hidden; f < truth.boxes.size() && back < 0; f++) if (truth.clear(f)) back = f;
        double lostAt = first(rows, "lost").getDouble("timeMs");
        double foundAt = first(rows, "recovered").getDouble("timeMs");
        assertTrue("lost within 0.5 s of hidden", lostAt <= Truth.timeMs(hidden) + 500);
        assertTrue("found within 1 s of back", foundAt <= Truth.timeMs(back) + 1000);
        for (int i = 0; i < rows.length(); i++) {
            double t = rows.getJSONObject(i).getDouble("timeMs");
            assertFalse("no rows across the gap", t > lostAt && t < foundAt);
        }
        foundOnTheChair(rows, truth, 1);

        // Streamed: the lost and recovered rows, and the state on every running event.
        StringBuilder all = new StringBuilder();
        for (String batch : new ArrayList<>(streamed)) if (batch.startsWith(id)) all.append(batch);
        assertTrue(all.toString().contains("\"state\":\"lost\""));
        assertTrue(all.toString().contains("\"state\":\"recovered\""));
        List<String> events = sentOf(id);
        boolean anyRunning = false;
        for (String event : events) {
            if (event.startsWith("running ")) {
                anyRunning = true;
                assertEquals("running {\"on\":true}", event);
            }
        }
        assertTrue(events.toString(), anyRunning);
    }

    @Test
    public void goingBackTheChairIsFoundAgainAndTheArmchairIsNeverTaken() throws Exception {
        Models.Loaded model = testModel();
        Truth truth = new Truth(asset("cover-pair.json"));
        File video = copy("cover-pair.mp4", "cover-pair.mp4");
        int start = 220;
        String id = add(boxRequest(video, Truth.timeMs(start), truth.boxes.get(start), "chair", model.id));
        waitFor(id, "done");
        JSONArray rows = jobs.job(id).getJSONObject("path").getJSONArray("rows");
        Log.i(TAG, "cover-pair backwards: recovered " + first(rows, "recovered") + ", lost " + first(rows, "lost"));
        // In time order going back: tracked, recovered, a gap, lost, tracked to the start frame.
        assertEquals(Arrays.asList("recovered", "lost"), notTracked(rows));
        int hidden = -1;
        for (int f = truth.boxes.size() - 1; f >= 0 && hidden < 0; f--) if (truth.hidden(f)) hidden = f;
        int back = -1;
        for (int f = hidden; f >= 0 && back < 0; f--) if (truth.clear(f)) back = f;
        assertTrue("lost within 0.5 s of hidden", first(rows, "lost").getDouble("timeMs") >= Truth.timeMs(hidden) - 500);
        assertTrue("found within 1 s of back", first(rows, "recovered").getDouble("timeMs") >= Truth.timeMs(back) - 1000);
        foundOnTheChair(rows, truth, -1);
        for (int i = 0; i < rows.length(); i++) {
            assertFalse("never on the armchair: " + rows.getJSONObject(i), centreInside(rows.getJSONObject(i), truth.second));
        }
    }

    /** Waits until job {@code id} has streamed its lost row, and checks it is still running. */
    private void waitForTheGap(String id) throws Exception {
        long until = System.currentTimeMillis() + 300_000;
        while (System.currentTimeMillis() < until) {
            for (String batch : new ArrayList<>(streamed)) {
                if (batch.startsWith(id) && batch.contains("\"state\":\"lost\"")) {
                    assertEquals("running", jobs.job(id).getString("state"));
                    return;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no lost row streamed: " + sentOf(id));
    }

    @Test
    public void aDetectOnTheModelWhileTheTrackLooksResolvesAndTheTrackStillFindsAgain() throws Exception {
        Models.Loaded model = testModel();
        Truth truth = new Truth(asset("cover.json"));
        File video = copy("cover.mp4", "cover.mp4");
        String id = add(boxRequest(video, 0, truth.boxes.get(0), "chair", model.id));
        waitForTheGap(id);
        DetectRequest request = DetectRequest.parse(
            new JSONObject().put("modelId", model.id).put("video", video.getPath()).put("timeMs", 1000),
            Models::labels,
            (path) -> 8000.0
        );
        // As the plugin runs it: on the model's thread, between the track's detector runs.
        JSONObject found = model.thread.submit(() -> Models.detect(context(), model, request)).get(30, TimeUnit.SECONDS);
        assertEquals("running", jobs.job(id).getString("state"));
        assertTrue(found.toString(), found.getJSONArray("detections").toString().contains("\"label\":\"chair\""));
        waitFor(id, "done");
        assertEquals(Arrays.asList("lost", "recovered"), notTracked(jobs.job(id).getJSONObject("path").getJSONArray("rows")));
    }

    @Test
    public void aTrackCancelledWhileItLooksEndsCancelledAndClosesItsUnloadedModel() throws Exception {
        Models.Loaded model = testModel();
        Truth truth = new Truth(asset("cover.json"));
        File video = copy("cover.mp4", "cover.mp4");
        String id = add(boxRequest(video, 0, truth.boxes.get(0), "chair", model.id));
        waitForTheGap(id);
        CountDownLatch unloaded = new CountDownLatch(1);
        assertNotNull(Models.unload(model.id, unloaded::countDown));
        assertTrue(unloaded.await(30, TimeUnit.SECONDS));
        assertFalse("the track still holds the model", model.thread.isShutdown());
        jobs.cancel(id);
        waitFor(id, "cancelled");
        assertFalse("a cancelled job has no path", jobs.job(id).has("path"));
        long until = System.currentTimeMillis() + 30_000;
        while (!model.thread.isTerminated() && System.currentTimeMillis() < until) Thread.sleep(20);
        assertTrue("the model's thread ends once the cancelled track gives the model up", model.thread.isTerminated());
        assertNull(Models.heldBy(id));
    }

    @Test
    public void aRequestRefusedBeforeItIsQueuedTakesNoHold() throws Exception {
        Models.Loaded model = testModel();
        Truth truth = new Truth(asset("cover.json"));
        File video = copy("cover.mp4", "cover.mp4");
        char[] title = new char[20_000];
        Arrays.fill(title, 'a');
        // WorkManager refuses input data over 10 KB, before the job holds the model.
        JSONObject options = boxRequest(video, 0, truth.boxes.get(0), "chair", model.id).put("notificationTitle", new String(title));
        try {
            add(options);
            throw new AssertionError("queued");
        } catch (IllegalStateException tooLarge) {
            // Expected.
        }
        Models.unload(model.id, () -> {});
        long until = System.currentTimeMillis() + 30_000;
        while (!model.thread.isTerminated() && System.currentTimeMillis() < until) Thread.sleep(20);
        assertTrue("no hold is left on the model", model.thread.isTerminated());
    }

    /**
     * A find-again job queued behind a long track, its hold given up as when the process that
     * held the model has ended, and the model unloaded: when it runs it loads the model again
     * from {@code file}, or turns find-again off if that fails.
     */
    private String outlived(File file, boolean removeTheFile) throws Exception {
        Models.Loaded model = load(file.getPath());
        Truth truth = new Truth(asset("cover.json"));
        File video = copy("cover.mp4", "cover.mp4");
        String blocker = add(
            new JSONObject()
                .put("video", longClip.getPath())
                .put("startTimeMs", 0)
                .put("points", new JSONArray().put(new JSONObject().put("x", 0.5).put("y", 0.2)))
        );
        long until = System.currentTimeMillis() + 60_000;
        while (!"running".equals(jobs.job(blocker).getString("state")) && System.currentTimeMillis() < until) Thread.sleep(20);
        String id = add(boxRequest(video, 0, truth.boxes.get(0), "chair", model.id));
        assertEquals("queued", jobs.job(id).getString("state"));
        Models.release(id);
        Models.unload(model.id, () -> {});
        if (removeTheFile) assertTrue(file.delete());
        jobs.cancel(blocker);
        waitFor(id, "done");
        return id;
    }

    @Test
    public void aJobRunAfterItsProcessEndedLoadsTheModelAgain() throws Exception {
        assumeTrue("npm run models:fetch puts the test model in models/android", hasAsset("yolox_nano.tflite"));
        String id = outlived(copy("yolox_nano.tflite", "reloaded.tflite"), false);
        JSONObject job = jobs.job(id);
        assertEquals("{\"on\":true}", job.getJSONObject("findAgain").toString());
        assertEquals(Arrays.asList("lost", "recovered"), notTracked(job.getJSONObject("path").getJSONArray("rows")));
    }

    @Test
    public void aJobRunAfterItsProcessEndedWhoseModelIsGoneTracksWithoutFindAgain() throws Exception {
        assumeTrue("npm run models:fetch puts the test model in models/android", hasAsset("yolox_nano.tflite"));
        String id = outlived(copy("yolox_nano.tflite", "removed.tflite"), true);
        JSONObject job = jobs.job(id);
        JSONObject state = job.getJSONObject("findAgain");
        assertFalse(state.getBoolean("on"));
        assertEquals(FindAgain.OFF_MODEL, state.getString("off"));
        assertFalse(state.getString("message").isEmpty());
        JSONArray rows = job.getJSONObject("path").getJSONArray("rows");
        // The plain tracker's path: no recovered row, and nothing after a lost row if there is one.
        List<String> states = notTracked(rows);
        assertFalse(states.contains("recovered"));
        if (states.contains("lost")) assertEquals("lost", rows.getJSONObject(rows.length() - 1).getString("state"));
        boolean said = false;
        for (String event : sentOf(id)) said |= event.startsWith("running ") && event.contains(FindAgain.OFF_MODEL);
        assertTrue("a running event says it is off: " + sentOf(id), said);
    }

    /** The README's measurements: how long the cover clip takes with find-again on and off, in the log. */
    @Test
    public void howLongTheCoverClipTakesWithFindAgainOnAndOff() throws Exception {
        Models.Loaded model = testModel();
        Truth truth = new Truth(asset("cover.json"));
        File video = copy("cover.mp4", "cover.mp4");
        JSONObject on = boxRequest(video, 0, truth.boxes.get(0), null, model.id).put("stream", false);
        JSONObject off = new JSONObject(on.toString());
        off.remove("findAgain");
        for (JSONObject options : Arrays.asList(off, on)) {
            long began = System.nanoTime();
            String id = add(options);
            waitFor(id, "done");
            double seconds = (System.nanoTime() - began) / 1e9;
            int rows = jobs.job(id).getJSONObject("path").getJSONArray("rows").length();
            Log.i(TAG, "cover.mp4, find-again " + (options.has("findAgain") ? "on" : "off") + ": " + seconds + " s, " + rows + " rows");
        }
    }

    @Test
    public void onAnEquirectangularClipTheChairIsFoundAgainWhereItComesOutAcrossTheEdge() throws Exception {
        Models.Loaded model = testModel();
        SphereTruth truth = new SphereTruth(asset("edge-cover.json"));
        File video = copy("edge-cover.mp4", "edge-cover.mp4");
        String id = add(boxRequest(video, 0, truth.boxes.get(0), null, model.id).put("projection", "equirectangular"));
        waitFor(id, "done", SPHERE_WAIT_MS);
        JSONObject job = jobs.job(id);
        assertEquals("chair", job.getString("label"));
        assertEquals("{\"on\":true}", job.getJSONObject("findAgain").toString());
        JSONArray rows = job.getJSONObject("path").getJSONArray("rows");
        Log.i(TAG, "edge-cover forwards: lost " + first(rows, "lost") + ", recovered " + first(rows, "recovered"));
        assertEquals(Arrays.asList("lost", "recovered"), notTracked(rows));
        int hidden = truth.hidden.indexOf(true);
        int clear = -1;
        for (int f = hidden; f < truth.boxes.size() && clear < 0; f++) if (truth.clear.get(f)) clear = f;
        float[] out = truth.boxes.get(clear);
        assertTrue("the chair comes out from behind the panel across the edge", out[0] + out[2] > 1);
        double lostAt = first(rows, "lost").getDouble("timeMs");
        double foundAt = first(rows, "recovered").getDouble("timeMs");
        assertTrue("lost within 0.5 s of hidden", lostAt <= Truth.timeMs(hidden) + 500);
        assertTrue("found within 1 s of clear", foundAt <= Truth.timeMs(clear) + 1000);
        for (int i = 0; i < rows.length(); i++) {
            double t = rows.getJSONObject(i).getDouble("timeMs");
            assertFalse("no rows across the gap", t > lostAt && t < foundAt);
        }
        foundOnTheChairOnSphere(rows, truth, 1);
    }

    @Test
    public void onAnEquirectangularClipGoingBackTheArmchairAcrossTheEdgeIsNeverTaken() throws Exception {
        Models.Loaded model = testModel();
        SphereTruth truth = new SphereTruth(asset("edge-cover-pair.json"));
        File video = copy("edge-cover-pair.mp4", "edge-cover-pair.mp4");
        int start = 220;
        String id = add(
            boxRequest(video, Truth.timeMs(start), truth.boxes.get(start), "chair", model.id).put("projection", "equirectangular")
        );
        waitFor(id, "done", SPHERE_WAIT_MS);
        JSONArray rows = jobs.job(id).getJSONObject("path").getJSONArray("rows");
        Log.i(TAG, "edge-cover-pair backwards: recovered " + first(rows, "recovered") + ", lost " + first(rows, "lost"));
        assertEquals(Arrays.asList("recovered", "lost"), notTracked(rows));
        int hidden = truth.hidden.lastIndexOf(true);
        int clear = -1;
        for (int f = hidden; f >= 0 && clear < 0; f--) if (truth.clear.get(f)) clear = f;
        assertTrue("lost within 0.5 s of hidden", first(rows, "lost").getDouble("timeMs") >= Truth.timeMs(hidden) - 500);
        assertTrue("found within 1 s of clear", first(rows, "recovered").getDouble("timeMs") >= Truth.timeMs(clear) - 1000);
        foundOnTheChairOnSphere(rows, truth, -1);
        boolean across = false;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            assertFalse("never on the armchair: " + row, centreInsideOnSphere(row, truth.second));
            if (row.getString("state").equals("tracked")) {
                float[] b = Truth.box(row.getJSONObject("box"));
                across |= b[0] + b[2] > 1;
            }
        }
        assertTrue("followed across the edge before the panel", across);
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

    /** Polls job {@code id} to its end, and fails if the foreground service was ever up meanwhile. */
    private void ordinaryWorkUntilDone(String id) throws Exception {
        long until = System.currentTimeMillis() + SPHERE_WAIT_MS;
        while (!"done".equals(jobs.job(id).getString("state")) && System.currentTimeMillis() < until) {
            assertFalse("ordinary work: " + jobs.job(id), foreground());
            Thread.sleep(100);
        }
        assertEquals("done", jobs.job(id).getString("state"));
    }

    @Test
    public void aFindAgainTrackOnAnEquirectangularClipUnderTheFootageLimitRunsAsAForegroundService() throws Exception {
        Models.Loaded model = testModel();
        SphereTruth sphere = new SphereTruth(asset("edge-cover.json"));
        File sphereVideo = copy("edge-cover.mp4", "edge-cover.mp4");
        Truth flat = new Truth(asset("cover.json"));
        File flatVideo = copy("cover.mp4", "cover.mp4");
        // Both clips are 8 s, under the 60 s limit.
        JSONObject finding = boxRequest(sphereVideo, 0, sphere.boxes.get(0), null, model.id).put("projection", "equirectangular");
        JSONObject notFinding = new JSONObject(finding.toString());
        notFinding.remove("findAgain");
        ordinaryWorkUntilDone(add(notFinding));
        ordinaryWorkUntilDone(add(boxRequest(flatVideo, 0, flat.boxes.get(0), null, model.id)));

        String id = add(finding);
        waitFor(id, "running");
        long until = System.currentTimeMillis() + 20_000;
        while (!foreground() && System.currentTimeMillis() < until) Thread.sleep(50);
        assertTrue("a foreground service while it runs", foreground());
        assertEquals("running", jobs.job(id).getString("state"));
        jobs.cancel(id);
        waitFor(id, "cancelled");
        until = System.currentTimeMillis() + 20_000;
        while (foreground() && System.currentTimeMillis() < until) Thread.sleep(50);
        assertFalse("no foreground service once it has ended", foreground());
    }
}
