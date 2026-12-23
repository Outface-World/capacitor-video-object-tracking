package io.github.sandman92.videoobjecttracking;

import android.content.Context;
import android.util.Log;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The plugin's Android side: start a track, read its job, cancel it, and pass its progress and
 * rows on as events; load models, detect with them and time them. {@code src/definitions.ts} is
 * the API; {@link TrackJobs} holds the jobs and {@link Models} the models.
 */
@CapacitorPlugin(name = "VideoObjectTracking")
public class VideoObjectTrackingPlugin extends Plugin {

    private static final String TAG = TrackWorker.TAG;

    /**
     * Where this plugin's calls run, one at a time and in the order they came: off Capacitor's
     * shared plugin thread, since they read files and wait on WorkManager.
     */
    private final ExecutorService work = Executors.newSingleThreadExecutor();

    private TrackJobs jobs;
    private TrackEvents.Sink sink;

    @Override
    public void load() {
        jobs = new TrackJobs(getContext());
        sink = new TrackEvents.Sink() {
            @Override
            public void progress(String id, String state, double progress, String failureJson, String findAgainJson) {
                try {
                    JSObject event = new JSObject();
                    event.put("jobId", id);
                    event.put("state", state);
                    event.put("progress", progress);
                    if (failureJson != null) event.put("failure", new JSObject(failureJson));
                    if (findAgainJson != null) event.put("findAgain", new JSObject(findAgainJson));
                    notifyListeners("trackProgress", event);
                } catch (JSONException impossible) {
                    Log.w(TAG, "track " + id + ": unreadable failure", impossible);
                }
            }

            @Override
            public void rows(String id, int run, boolean forward, String rowsJson, double reachedMs) {
                try {
                    JSObject event = new JSObject();
                    event.put("jobId", id);
                    event.put("run", run);
                    event.put("direction", forward ? "forward" : "backward");
                    event.put("rows", new JSArray(rowsJson));
                    event.put("reachedMs", reachedMs);
                    notifyListeners("trackRows", event);
                } catch (JSONException impossible) {
                    Log.w(TAG, "track " + id + ": unreadable rows", impossible);
                }
            }
        };
        TrackEvents.listen(sink);
        work.execute(jobs::prune);
    }

    @Override
    protected void handleOnDestroy() {
        // A new activity's plugin may listen already: the old one is destroyed after the new one loads.
        TrackEvents.unlisten(sink);
        work.shutdown();
        jobs.close();
    }

    @PluginMethod
    public void isAvailable(PluginCall call) {
        JSObject result = new JSObject();
        result.put("available", true);
        call.resolve(result);
    }

    @PluginMethod
    public void track(PluginCall call) {
        Context context = getContext();
        work.execute(() -> {
            TrackRequest request;
            try {
                request = TrackRequest.parse(
                    call.getData(),
                    (video) -> VideoFile.durationMs(context, video),
                    (video) -> VideoFile.shownSize(context, video),
                    (modelId) -> Models.get(modelId) != null
                );
            } catch (TrackRequest.Refusal refusal) {
                call.reject(refusal.getMessage(), refusal.code);
                return;
            }
            try {
                JSObject result = new JSObject();
                result.put("jobId", jobs.add(request));
                call.resolve(result);
            } catch (TrackRequest.Refusal refusal) {
                call.reject(refusal.getMessage(), refusal.code);
            } catch (Exception error) {
                call.reject("The track could not be started: " + error.getMessage(), error);
            }
        });
    }

    @PluginMethod
    public void getJob(PluginCall call) {
        String id = call.getString("jobId");
        if (id == null) {
            call.reject("jobId is required", "invalid-options");
            return;
        }
        work.execute(() -> {
            try {
                call.resolve(JSObject.fromJSONObject(jobs.job(id)));
            } catch (Exception error) {
                call.reject("The job could not be read: " + error.getMessage(), error);
            }
        });
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        String id = call.getString("jobId");
        if (id == null) {
            call.reject("jobId is required", "invalid-options");
            return;
        }
        work.execute(() -> {
            try {
                jobs.cancel(id);
                call.resolve();
            } catch (Exception error) {
                call.reject("The job could not be cancelled: " + error.getMessage(), error);
            }
        });
    }

    @PluginMethod
    public void loadModel(PluginCall call) {
        LoadRequest request;
        try {
            request = LoadRequest.parse(call.getData());
        } catch (Refusal refusal) {
            call.reject(refusal.getMessage(), refusal.code);
            return;
        }
        Context context = getContext();
        ExecutorService thread = Models.newThread();
        thread.execute(() -> {
            try {
                call.resolve(JSObject.fromJSONObject(Models.load(context, request, thread).json()));
            } catch (Refusal refusal) {
                thread.shutdown();
                call.reject(refusal.getMessage(), refusal.code);
            } catch (Exception | Error error) {
                // An Error too: it would end the model's thread and the app's process unanswered.
                thread.shutdown();
                call.reject("The model could not be loaded: " + error.getMessage(), "load-failed", cause(error));
            }
        });
    }

    @PluginMethod
    public void unloadModel(PluginCall call) {
        String id = call.getString("modelId");
        if (id == null || id.isEmpty()) {
            call.reject("modelId is required", "invalid-options");
            return;
        }
        // Resolved after the calls already made on it; closed then, or when the last track holding it ends.
        if (Models.unload(id, call::resolve) == null) call.reject("No model " + id + " is loaded", "unknown-model");
    }

    @PluginMethod
    public void detect(PluginCall call) {
        Context context = getContext();
        JSONObject options = call.getData();
        Object id = options.opt("modelId");
        Models.Loaded model = id instanceof String ? Models.get((String) id) : null;
        Runnable work = () -> {
            DetectRequest request;
            try {
                // A call made before the model was unloaded still finds it.
                request = DetectRequest.parse(
                    options,
                    (asked) -> model != null && model.id.equals(asked) ? model.description.labels : Models.labels(asked),
                    (video) -> VideoFile.durationMs(context, video),
                    (video) -> VideoFile.shownSize(context, video)
                );
            } catch (Refusal refusal) {
                call.reject(refusal.getMessage(), refusal.code);
                return;
            }
            try {
                call.resolve(JSObject.fromJSONObject(Models.detect(context, model, request)));
            } catch (FrameReader.Unreadable unreadable) {
                call.reject("The device cannot read this file as video: " + unreadable.getMessage(), "unreadable-video");
            } catch (Exception | Error error) {
                call.reject("Detection failed: " + error.getMessage(), "failed", cause(error));
            }
        };
        if (model != null) {
            model.thread.execute(work);
        } else {
            work.run();
        }
    }

    @PluginMethod
    public void deviceInfo(PluginCall call) {
        try {
            call.resolve(JSObject.fromJSONObject(DeviceInfo.read(getContext())));
        } catch (JSONException impossible) {
            call.reject("The device could not be read: " + impossible.getMessage(), "failed");
        }
    }

    @PluginMethod
    public void benchmark(PluginCall call) {
        String id = call.getString("modelId");
        if (id == null || id.isEmpty()) {
            call.reject("modelId is required", "invalid-options");
            return;
        }
        Models.Loaded model = Models.get(id);
        if (model == null) {
            call.reject("No model " + id + " is loaded", "unknown-model");
            return;
        }
        model.thread.execute(() -> {
            try {
                call.resolve(JSObject.fromJSONObject(Models.benchmark(model)));
            } catch (Exception | Error error) {
                call.reject("The model could not be run: " + error.getMessage(), "failed", cause(error));
            }
        });
    }

    /** {@code PluginCall.reject} takes an Exception, so an Error is wrapped in one. */
    private static Exception cause(Throwable error) {
        return error instanceof Exception ? (Exception) error : new Exception(error);
    }
}
