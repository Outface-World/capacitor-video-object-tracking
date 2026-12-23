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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The models the app has loaded, for the life of the process. Each has a thread of its own, where
 * it is loaded, run and closed, so calls on one model run one at a time in the order made. A track
 * that finds its subject again holds its model until the track ends, unloaded or not.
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
        /** What loaded it, to load it again in a later process. */
        final LoadRequest request;
        /** Tracks that hold it; guarded by {@link #HOLDS}. */
        private int holds = 0;
        /** Taken out of the list by {@code unloadModel()}; guarded by {@link #HOLDS}. */
        private boolean unloaded = false;

        Loaded(
            String id,
            ModelDescription description,
            YoloxLayout layout,
            ExecutorService thread,
            ByteBuffer file,
            Accelerators.Chosen chosen,
            float[] input,
            float[] output,
            LoadRequest request
        ) {
            this.request = request;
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
    /** The model each track that finds again holds, by job id. */
    private static final Map<String, Loaded> HELD = new ConcurrentHashMap<>();
    /** Held to take or give up a hold, and to unload. */
    private static final Object HOLDS = new Object();

    private Models() {}

    static ExecutorService newThread() {
        return Executors.newSingleThreadExecutor((work) -> new Thread(work, "video-object-tracking-model"));
    }

    static Loaded get(String id) {
        return id == null ? null : LOADED.get(id);
    }

    /** Take the model out of the list and nothing more: the caller closes it. */
    static Loaded remove(String id) {
        return id == null ? null : LOADED.remove(id);
    }

    /** {@code unloadModel()}: unlist; {@code afterCalls} runs after earlier calls, and after the close if no track holds it. */
    static Loaded unload(String id, Runnable afterCalls) {
        synchronized (HOLDS) {
            Loaded model = id == null ? null : LOADED.remove(id);
            if (model == null) return null;
            model.unloaded = true;
            if (model.holds > 0) {
                model.thread.execute(afterCalls);
                return model;
            }
            // Closed before the caller hears, so unloadModel() resolves with the model gone.
            model.thread.execute(model.runner::close);
            model.thread.execute(afterCalls);
            model.thread.shutdown();
            return model;
        }
    }

    /** Hold the listed model {@code modelId} for job {@code jobId} until {@link #release}. False if it is not listed. */
    static boolean hold(String jobId, String modelId) {
        synchronized (HOLDS) {
            Loaded model = modelId == null ? null : LOADED.get(modelId);
            if (model == null) return false;
            model.holds++;
            HELD.put(jobId, model);
            return true;
        }
    }

    /** The model job {@code jobId} holds in this process, or null. */
    static Loaded heldBy(String jobId) {
        return HELD.get(jobId);
    }

    /** Job {@code jobId} needs its model no more: closed now if it was unloaded and no other track holds it. */
    static void release(String jobId) {
        synchronized (HOLDS) {
            Loaded model = HELD.remove(jobId);
            if (model != null && --model.holds == 0 && model.unloaded) close(model);
        }
    }

    /** Close after the calls already made on it, on its own thread. */
    static void close(Loaded model) {
        model.thread.execute(model.runner::close);
        model.thread.shutdown();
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
        Loaded model = open(context, request, thread);
        LOADED.put(model.id, model);
        return model;
    }

    /** Load a model on {@code thread} without listing it: for a job that runs after the process that held its model. */
    static Loaded open(Context context, LoadRequest request, ExecutorService thread) throws Refusal {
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
        return new Loaded(UUID.randomUUID().toString(), description, layout, thread, file, chosen, input, output, request);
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

    /** The model as a track's detector: each run takes its turn on the model's thread with {@code detect()}'s. */
    static FindAgain.Detector detector(Loaded model) {
        return detector(model, false);
    }

    /**
     * The same, for an equirectangular video for {@code sphere}: the model runs on each of
     * {@link SphereDetect#VIEWS}, or on {@link SphereDetect#near} round a box.
     */
    static FindAgain.Detector detector(Loaded model, boolean sphere) {
        if (!sphere) return (frame, label) -> onThread(model, () -> detect(model, frame, label));
        return new FindAgain.Detector() {
            @Override
            public List<YoloxDecoder.Detection> detect(LumaFrame frame, String label) throws Exception {
                List<Sphere.View> views = SphereDetect.views(model.layout.width, model.layout.height);
                return onThread(model, () -> detectOnSphere(model, frame, label, views));
            }

            @Override
            public List<YoloxDecoder.Detection> detectNear(LumaFrame frame, String label, float[] box) throws Exception {
                Sphere.View view = SphereDetect.near(box, model.layout.width, model.layout.height);
                return onThread(model, () -> detectOnSphere(model, frame, label, Collections.singletonList(view)));
            }
        };
    }

    /** {@code work} on the model's thread, waited for. */
    private static List<YoloxDecoder.Detection> onThread(Loaded model, Callable<List<YoloxDecoder.Detection>> work) throws Exception {
        Future<List<YoloxDecoder.Detection>> run = model.thread.submit(work);
        try {
            return run.get();
        } catch (InterruptedException stopped) {
            run.cancel(true);
            throw stopped;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            throw cause instanceof Exception ? (Exception) cause : new Exception(cause);
        }
    }

    /** Which of the model's labels to keep: {@code label} alone, or every label for null. */
    private static boolean[] keep(Loaded model, String label) {
        if (label == null) return null;
        String[] labels = model.description.labels;
        boolean[] keep = new boolean[labels.length];
        for (int i = 0; i < labels.length; i++) keep[i] = labels[i].equals(label);
        return keep;
    }

    /**
     * One equirectangular tracking frame through {@code model} on {@code views}, on its thread: each
     * subject once, its box as fractions of the frame, running on past the right edge where it lies
     * across it.
     */
    static List<YoloxDecoder.Detection> detectOnSphere(
        Loaded model,
        LumaFrame frame,
        String label,
        List<Sphere.View> views
    ) throws Exception {
        YoloxLayout layout = model.layout;
        boolean[] keep = keep(model, label);
        Letterbox.Yuv yuv = frame.yuv();
        List<SphereDetect.Found> found = SphereDetect.detect(
            views,
            (view) -> {
                Letterbox.fillView(yuv, view, layout.channelsFirst, model.input);
                model.runner.run(model.input, model.output);
                return YoloxDecoder.decode(
                    model.output,
                    layout,
                    model.description.labels,
                    view.width,
                    view.height,
                    keep,
                    FindAgain.MIN_CONFIDENCE,
                    Integer.MAX_VALUE
                );
            },
            YoloxDecoder.DEFAULT_MAX_RESULTS
        );
        List<YoloxDecoder.Detection> out = new ArrayList<>(found.size());
        for (SphereDetect.Found f : found) {
            double x = f.box[0] - Math.floor(f.box[0]);
            out.add(new YoloxDecoder.Detection(f.label, f.confidence, (float) x, (float) f.box[1], (float) f.box[2], (float) f.box[3]));
        }
        return out;
    }

    /** One tracking frame through {@code model}, on its thread: the detections of {@code label}, or of every label for null. */
    static List<YoloxDecoder.Detection> detect(Loaded model, LumaFrame frame, String label) throws Exception {
        Letterbox.fill(frame.yuv(), model.layout.width, model.layout.height, model.layout.channelsFirst, model.input);
        model.runner.run(model.input, model.output);
        return YoloxDecoder.decode(
            model.output,
            model.layout,
            model.description.labels,
            frame.width,
            frame.height,
            keep(model, label),
            FindAgain.MIN_CONFIDENCE,
            YoloxDecoder.DEFAULT_MAX_RESULTS
        );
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
