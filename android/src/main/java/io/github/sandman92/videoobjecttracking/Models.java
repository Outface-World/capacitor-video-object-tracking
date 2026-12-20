package io.github.sandman92.videoobjecttracking;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The models the app has loaded, for the life of the process. Each has a thread of its own, where
 * it is loaded, run and closed, so calls on one model run one at a time in the order made.
 * {@code docs/how-it-works.md} → "Models".
 */
final class Models {

    /** A loaded model. Touched only on its own thread, but for its id and description. */
    static final class Loaded {

        final String id;
        final ModelDescription description;
        final YoloxLayout layout;
        final ExecutorService thread;
        /** The model file, which LiteRT reads in place while the runner is open. */
        final ByteBuffer file;
        final ModelRunner runner;
        final String accelerator;
        final float[] input;
        final float[] output;

        Loaded(
            String id,
            ModelDescription description,
            YoloxLayout layout,
            ExecutorService thread,
            ByteBuffer file,
            Accelerators.Chosen chosen,
            float[] input,
            float[] output
        ) {
            this.id = id;
            this.description = description;
            this.layout = layout;
            this.thread = thread;
            this.file = file;
            this.runner = chosen.runner;
            this.accelerator = chosen.accelerator;
            this.input = input;
            this.output = output;
        }

        /** The API's {@code LoadedModel}. */
        JSONObject json() throws JSONException {
            return new JSONObject().put("modelId", id).put("description", description.json()).put("runsOn", runsOn());
        }

        JSONArray runsOn() {
            return new JSONArray().put(accelerator);
        }
    }

    private static final Map<String, Loaded> LOADED = new ConcurrentHashMap<>();

    private Models() {}

    static ExecutorService newThread() {
        return Executors.newSingleThreadExecutor((work) -> new Thread(work, "video-object-tracking-model"));
    }

    static Loaded get(String id) {
        return id == null ? null : LOADED.get(id);
    }

    /** Take the model out of the list: no call made from now on finds it. */
    static Loaded remove(String id) {
        return id == null ? null : LOADED.remove(id);
    }

    static String[] labels(String id) {
        Loaded model = get(id);
        return model == null ? null : model.description.labels;
    }

    /**
     * Load a model on {@code thread}, the thread it will run on, and list it. Refused as
     * {@code src/definitions.ts} lists the reasons; nothing stays open after a refusal.
     */
    static Loaded load(Context context, LoadRequest request, ExecutorService thread) throws Refusal {
        ByteBuffer file = read(context, request);
        if (!TfliteFile.isModel(file)) {
            throw new Refusal("not-a-model", "The file is not a LiteRT model (.tflite), which Android takes");
        }
        ModelDescription description = ModelDescription.resolve(
            ModelDescription.metadata(TfliteFile.metadata(file, TfliteFile.ENTRY)),
            request.given
        );
        Accelerators.Opener cpu = () -> LiteRtRunner.onCpu(file);
        Accelerators.Opener gpu = LiteRtRunner.gpuOffered() ? () -> LiteRtRunner.onGpu(file) : null;
        Accelerators.Chosen chosen;
        try {
            chosen = Accelerators.open(gpu, cpu);
        } catch (Exception | OutOfMemoryError error) {
            throw new Refusal("load-failed", "LiteRT could not load the model: " + error.getMessage());
        }
        YoloxLayout layout;
        float[] input;
        float[] output;
        try {
            layout = YoloxLayout.check(description, chosen.runner.inputs(), chosen.runner.outputs());
            input = new float[3 * layout.width * layout.height];
            output = new float[layout.anchors * (YoloxLayout.HEAD + layout.labels)];
        } catch (Refusal | RuntimeException | Error failed) {
            chosen.runner.close();
            throw failed;
        }
        Benchmark.generate(input);
        try {
            chosen = Accelerators.settle(chosen, cpu, (runner) -> runner.run(input, output));
        } catch (Exception | OutOfMemoryError error) {
            throw new Refusal("load-failed", "LiteRT could not run the model: " + error.getMessage());
        }
        Loaded model = new Loaded(UUID.randomUUID().toString(), description, layout, thread, file, chosen, input, output);
        LOADED.put(model.id, model);
        return model;
    }

    /** The model file's bytes: mapped where the file allows, else read whole. */
    private static ByteBuffer read(Context context, LoadRequest request) throws Refusal {
        if (request.file != null) {
            File file = new File(request.file);
            if (!file.exists()) throw new Refusal("no-file", "Nothing is at " + request.file);
            if (file.isDirectory()) throw new Refusal("not-a-model", "The path is a folder; Android takes a .tflite file");
            try (FileInputStream in = new FileInputStream(file); FileChannel channel = in.getChannel()) {
                return channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
            } catch (IOException unreadable) {
                throw new Refusal("load-failed", "The file cannot be read: " + unreadable.getMessage());
            }
        }
        try (
            AssetFileDescriptor asset = context.getAssets().openFd(request.bundle);
            FileInputStream in = asset.createInputStream();
            FileChannel channel = in.getChannel()
        ) {
            return channel.map(FileChannel.MapMode.READ_ONLY, asset.getStartOffset(), asset.getDeclaredLength());
        } catch (FileNotFoundException compressedOrMissing) {
            // A compressed asset has no file descriptor of its own: read it whole.
            return readWhole(context, request.bundle);
        } catch (IOException unreadable) {
            throw new Refusal("load-failed", "The app's file cannot be read: " + unreadable.getMessage());
        }
    }

    private static ByteBuffer readWhole(Context context, String path) throws Refusal {
        try (InputStream in = context.getAssets().open(path)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] chunk = new byte[256 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) bytes.write(chunk, 0, n);
            byte[] all = bytes.toByteArray();
            ByteBuffer buffer = ByteBuffer.allocateDirect(all.length).order(ByteOrder.nativeOrder());
            buffer.put(all).rewind();
            return buffer;
        } catch (FileNotFoundException missing) {
            throw new Refusal("no-file", "Nothing is at " + path + " in the app");
        } catch (IOException unreadable) {
            throw new Refusal("load-failed", "The app's file cannot be read: " + unreadable.getMessage());
        }
    }

    /** {@code detect()} on {@code model}'s thread, once {@code request} has been accepted. */
    static JSONObject detect(Context context, Loaded model, DetectRequest request) throws Exception {
        ColorFrames.Frame frame = ColorFrames.at(context, request.video, request.timeUs);
        if (request.sphere) return detectOnSphere(model, request, frame);
        Letterbox.fill(frame.yuv, model.layout.width, model.layout.height, model.layout.channelsFirst, model.input);
        model.runner.run(model.input, model.output);
        List<YoloxDecoder.Detection> detections = YoloxDecoder.decode(
            model.output,
            model.layout,
            model.description.labels,
            frame.yuv.shownWidth(),
            frame.yuv.shownHeight(),
            request.keep,
            request.minConfidence,
            request.maxResults
        );
        JSONArray list = new JSONArray();
        for (YoloxDecoder.Detection detection : detections) list.put(detection.json());
        return new JSONObject().put("timeMs", frame.timeUs / 1e3).put("detections", list);
    }

    /** {@code detect()} on an equirectangular frame: the model runs on each of {@link SphereDetect#VIEWS}. */
    private static JSONObject detectOnSphere(Loaded model, DetectRequest request, ColorFrames.Frame frame) throws Exception {
        YoloxLayout layout = model.layout;
        List<SphereDetect.Found> found = SphereDetect.detect(
            SphereDetect.views(layout.width, layout.height),
            (view) -> {
                Letterbox.fillView(frame.yuv, view, layout.channelsFirst, model.input);
                model.runner.run(model.input, model.output);
                return YoloxDecoder.decode(
                    model.output,
                    layout,
                    model.description.labels,
                    view.width,
                    view.height,
                    request.keep,
                    request.minConfidence,
                    Integer.MAX_VALUE
                );
            },
            request.maxResults
        );
        JSONArray list = new JSONArray();
        for (SphereDetect.Found detection : found) list.put(detection.json());
        return new JSONObject().put("timeMs", frame.timeUs / 1e3).put("detections", list);
    }

    /** {@code benchmark()} on {@code model}'s thread. */
    static JSONObject benchmark(Loaded model) throws Exception {
        Benchmark result = Benchmark.run(model.runner, model.input, model.output, Benchmark.WARM_UP_RUNS, Benchmark.RUNS, System::nanoTime);
        return new JSONObject()
            .put("medianMs", Math.round(result.medianMs * 100) / 100.0)
            .put("runs", result.runs)
            .put("warmUpRuns", result.warmUpRuns)
            .put("runsOn", model.runsOn());
    }
}
