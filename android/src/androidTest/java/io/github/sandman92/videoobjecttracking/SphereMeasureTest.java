package io.github.sandman92.videoobjecttracking;

import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The README's 360° measurements, on the clip {@code npm run fixtures:sphere -- --measure} makes,
 * pushed to the device. Skipped unless the runner argument {@code measureVideo} names it:
 *
 * <pre>
 * adb push "$TMPDIR/equirectangular-5760.mp4" /data/local/tmp/
 * ./gradlew connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=io.github.sandman92.videoobjecttracking.SphereMeasureTest \
 *   -Pandroid.testInstrumentationRunnerArguments.measureVideo=/data/local/tmp/equirectangular-5760.mp4
 * </pre>
 *
 * The times are in logcat under {@code SphereMeasureTest}.
 */
@RunWith(AndroidJUnit4.class)
public class SphereMeasureTest {

    private static final String TAG = "SphereMeasureTest";

    private final Context assets = InstrumentationRegistry.getInstrumentation().getContext();
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final ExecutorService thread = Models.newThread();
    private Models.Loaded loaded;

    @After
    public void unload() {
        if (loaded != null) Models.remove(loaded.id).runner.close();
        thread.shutdown();
    }

    private static String video() {
        Bundle arguments = InstrumentationRegistry.getArguments();
        String path = arguments.getString("measureVideo");
        assumeTrue("the runner argument measureVideo names the 5.7K clip", path != null && new File(path).canRead());
        return path;
    }

    private boolean hasAsset(String name) {
        try (InputStream in = assets.getAssets().open(name)) {
            return in.read() >= 0;
        } catch (IOException missing) {
            return false;
        }
    }

    /** 30 s from the first frame, with a box round the card, which starts at the middle of the frame. */
    @Test
    public void tracksThirtySecondsWithABox() throws Exception {
        String path = video();
        TrackRequest request = TrackRequest.parse(
            new JSONObject()
                .put("video", path)
                .put("startTimeMs", 0)
                .put("projection", "equirectangular")
                .put("range", new JSONObject().put("startMs", 0).put("endMs", 30000))
                .put("box", new JSONObject().put("x", 0.46).put("y", 0.417).put("width", 0.08).put("height", 0.166)),
            (p) -> VideoFile.durationMs(context, p),
            (p) -> VideoFile.shownSize(context, p)
        );
        long began = System.nanoTime();
        List<TrackRow> rows = new TrackRun(
            () -> new FrameSource(context, path, FrameSource.SPHERE_SHORT_SIDE),
            request.coords,
            true,
            true,
            request.startTimeUs,
            request.rangeStartUs,
            request.rangeEndUs,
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
        long lost = rows
            .stream()
            .filter((row) -> !row.anyTracked())
            .count();
        Log.i(TAG, "track: " + rows.size() + " rows, " + lost + " lost, in " + (System.nanoTime() - began) / 1e6 + " ms");
    }

    @Test
    public void detectsOneFrame() throws Exception {
        String path = video();
        assumeTrue("npm run models:fetch puts the test model in models/android", hasAsset("yolox_nano.tflite"));
        loaded = Models.load(context, LoadRequest.parse(new JSONObject("{\"path\":\"yolox_nano.tflite\"}")), thread);
        DetectRequest request = DetectRequest.parse(
            new JSONObject().put("modelId", loaded.id).put("video", path).put("timeMs", 1000).put("projection", "equirectangular"),
            Models::labels,
            (p) -> VideoFile.durationMs(context, p),
            (p) -> VideoFile.shownSize(context, p)
        );
        long began = System.nanoTime();
        JSONObject result = Models.detect(context, loaded, request);
        Log.i(TAG, "detect: " + result.getJSONArray("detections") + " in " + (System.nanoTime() - began) / 1e6 + " ms");
    }
}
