package io.github.sandman92.videoobjecttracking;

import android.content.Context;
import android.util.Log;
import androidx.work.BackoffPolicy;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The tracks the app has asked for: start one, read its job, cancel it. Each is a WorkManager job
 * ({@link TrackWorker}) on one chain, never cancelled at WorkManager's level: that would cancel
 * the jobs queued behind it too. {@code docs/how-it-works.md} → "Jobs on Android".
 */
final class TrackJobs {

    private static final String TAG = TrackWorker.TAG;
    /** The unique work every track is appended to, and the tag every track carries. */
    static final String CHAIN = "video-object-tracking";
    private static final String JOB_TAG = "video-object-tracking-job:";

    private final Context context;
    private final JobFiles files;

    /**
     * Where the start-frame checks run, one at a time: off the caller's thread, so no call waits
     * for one, and on a single thread, since each holds a hardware decoder beside the running job's.
     */
    private final ExecutorService checks = Executors.newSingleThreadExecutor();

    private final SeedChecks seedChecks = new SeedChecks(
        new SeedChecks.Outcomes() {
            @Override
            public void nothingToFollow(String id, TrackRun.Failure failure) {
                failFromCheck(id, failure);
            }

            @Override
            public void checkFailed(String id, Exception error) {
                Log.w(TAG, "track " + id + ": start-frame check failed", error);
            }
        }
    );

    TrackJobs(Context context) {
        this.context = context.getApplicationContext();
        this.files = TrackWorker.files(this.context);
    }

    /** The plugin is going: the checks already asked for still run. */
    void close() {
        checks.shutdown();
    }

    /** Queue a track. Returns its job id once WorkManager holds it, so a read straight after finds the job. */
    String add(TrackRequest request) throws Exception {
        return add(request, TrackEvents.PROCESS);
    }

    /** What a job that finds again records for a run after its process ends: the model it holds and the settings. */
    private static JSONObject findAgainRecord(String id, TrackRequest request) throws JSONException {
        JSONObject find = new JSONObject()
            .put("modelId", request.findAgainModelId)
            .put("model", Models.heldBy(id).request.options)
            .putOpt("label", request.label)
            .put("threshold", (double) request.threshold);
        if (request.maxGapUs != Long.MAX_VALUE) find.put("maxGapUs", request.maxGapUs);
        return find;
    }

    /**
     * The same, as taken by the process named {@code process}. A track that finds again holds its
     * model from here; refused as {@code unknown-model} where the model was unloaded since the
     * request was read.
     */
    String add(TrackRequest request, String process) throws Exception {
        String id = UUID.randomUUID().toString();
        OneTimeWorkRequest job = new OneTimeWorkRequest.Builder(TrackWorker.class)
            .addTag(CHAIN)
            .addTag(JOB_TAG + id)
            // A stopped track starts again soon, rather than after WorkManager's 30 s and doubling.
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
            .setInputData(
                new Data.Builder()
                    .putString(TrackWorker.KEY_ID, id)
                    .putString(TrackWorker.KEY_VIDEO, request.video)
                    .putLong(TrackWorker.KEY_START_TIME_US, request.startTimeUs)
                    .putLong(TrackWorker.KEY_RANGE_START_US, request.rangeStartUs)
                    .putLong(TrackWorker.KEY_RANGE_END_US, request.rangeEndUs)
                    .putFloatArray(TrackWorker.KEY_COORDS, request.coords)
                    .putBoolean(TrackWorker.KEY_IS_BOX, request.isBox)
                    .putBoolean(TrackWorker.KEY_SPHERE, request.sphere)
                    .putBoolean(TrackWorker.KEY_STREAM, request.stream)
                    .putString(TrackWorker.KEY_TITLE, request.notificationTitle)
                    .putString(TrackWorker.KEY_PROCESS, process)
                    .build()
            )
            .build();
        if (request.findAgainModelId != null && !Models.hold(id, request.findAgainModelId)) {
            throw new TrackRequest.Refusal("unknown-model", "No model " + request.findAgainModelId + " is loaded");
        }
        // Held until `queued` is sent: the worker's `running` waits for it.
        synchronized (TrackEvents.ORDER) {
            try {
                if (request.label != null) files.noteLabel(id, request.label);
                if (request.findAgainModelId != null) files.noteFindAgain(id, findAgainRecord(id, request));
                keepAccess(id, request.video);
                WorkManager.getInstance(context)
                    .beginUniqueWork(CHAIN, ExistingWorkPolicy.APPEND_OR_REPLACE, job)
                    .enqueue()
                    .getResult()
                    .get();
            } catch (Exception notQueued) {
                TrackWorker.forgetAccess(context, files, id);
                files.removeLabel(id);
                files.removeFindAgain(id);
                Models.release(id);
                throw notQueued;
            }
            seedChecks.begin(id);
            TrackEvents.progress(id, "queued", 0, null);
        }
        checks.execute(() ->
            seedChecks.run(id, this::started, () ->
                new TrackRun(
                    () -> new FrameSource(context, request.video, request.sphere ? FrameSource.SPHERE_SHORT_SIDE : FrameSource.SHORT_SIDE),
                    request.coords,
                    request.isBox,
                    request.sphere,
                    request.startTimeUs,
                    request.rangeStartUs,
                    request.rangeEndUs,
                    TrackRun.BUFFER_BYTES
                ).check()
            )
        );
        return id;
    }

    /**
     * Keep the app's access to a content URI for the job's life, so the job can read its video
     * after the app's process ends. Access the app had kept already is left alone.
     */
    private void keepAccess(String id, String video) {
        if (!VideoFile.isContent(video)) return;
        boolean shared = files.accessNoted(video);
        if (!shared && !VideoFile.keepAccess(context, video)) return;
        try {
            files.noteAccess(id, video);
        } catch (IOException unrecorded) {
            // Not noted, it would never be given up.
            if (!shared) VideoFile.releaseAccess(context, video);
            Log.w(TAG, "track " + id + ": could not keep access to its video", unrecorded);
        }
    }

    /**
     * Stop a queued or running track, which leaves it {@code cancelled}; release one that has
     * ended, which leaves it {@code unknown}. Nothing for an id that is not known.
     */
    void cancel(String id) throws Exception {
        synchronized (TrackEvents.ORDER) {
            String state = job(id).getString("state");
            if ("queued".equals(state) || "running".equals(state)) {
                files.end(id, JobFiles.End.of(JobFiles.End.CANCELLED));
                seedChecks.forget(id);
                TrackWorker.forgetAccess(context, files, id);
                TrackEvents.end(id, "cancelled", 0, null);
            } else if (!"unknown".equals(state)) {
                files.end(id, JobFiles.End.of(JobFiles.End.RELEASED));
                files.removePath(id);
                files.removeLabel(id);
                files.removeFindAgain(id);
            }
        }
    }

    /** The start-frame check found nothing to follow: the job fails now, queued or running. */
    private void failFromCheck(String id, TrackRun.Failure failure) {
        synchronized (TrackEvents.ORDER) {
            try {
                String state = job(id).getString("state");
                if (!"queued".equals(state) && !"running".equals(state)) return;
                files.end(id, new JobFiles.End(JobFiles.End.FAILED, failure.reason, failure.getMessage(), failure.point));
                TrackWorker.forgetAccess(context, files, id);
                Log.w(TAG, "track " + id + " failed at the start-frame check: " + failure.getMessage());
                TrackEvents.end(id, "failed", 0, TrackWorker.failureJson(failure.reason, failure.getMessage(), failure.point));
            } catch (Exception error) {
                Log.w(TAG, "track " + id + ": could not record the start-frame check", error);
            }
        }
    }

    /** Remove what no job needs any more. An ended job's own record stays until it is released. */
    void prune() {
        synchronized (TrackEvents.ORDER) {
            try {
                Set<String> held = new HashSet<>();
                for (WorkInfo info : WorkManager.getInstance(context).getWorkInfosByTag(CHAIN).get()) {
                    for (String tag : info.getTags()) {
                        if (tag.startsWith(JOB_TAG)) held.add(tag.substring(JOB_TAG.length()));
                    }
                }
                for (String uri : files.prune(held)) VideoFile.releaseAccess(context, uri);
            } catch (Exception error) {
                Log.w(TAG, "could not clear old jobs' files", error);
            }
        }
    }

    private WorkInfo workInfo(String id) throws Exception {
        List<WorkInfo> infos = WorkManager.getInstance(context)
            .getWorkInfosByTag(JOB_TAG + id)
            .get();
        return infos.isEmpty() ? null : infos.get(infos.size() - 1);
    }

    /** Whether the job's worker is running (or done), so checks its own start frame. */
    private boolean started(String id) throws Exception {
        WorkInfo info = workInfo(id);
        if (info == null) return false;
        return info.getState() != WorkInfo.State.ENQUEUED && info.getState() != WorkInfo.State.BLOCKED;
    }

    private static JSONObject failed(JSONObject job, String reason, String message, int point) throws Exception {
        return job.put("state", "failed").put("failure", new JSONObject(TrackWorker.failureJson(reason, message, point)));
    }

    /** The API's {@code TrackJob} for {@code id}. */
    JSONObject job(String id) throws Exception {
        JSONObject job = new JSONObject().put("jobId", id).put("progress", 0);
        if (!JobFiles.isJobId(id)) return job.put("state", "unknown");
        synchronized (TrackEvents.ORDER) {
            JSONObject read = readJob(id, job);
            if ("unknown".equals(read.getString("state"))) return read;
            String label = files.label(id);
            if (label != null) read.put("label", label);
            JSONObject find = files.findAgain(id);
            if (find != null) read.put("findAgain", JobFiles.findAgainState(find));
            return read;
        }
    }

    /** {@link #job} without the label. The caller holds {@link TrackEvents#ORDER}. */
    private JSONObject readJob(String id, JSONObject job) throws Exception {
        JobFiles.End end = files.ended(id);
        if (end != null) {
            if (JobFiles.End.FAILED.equals(end.state)) return failed(job, end.reason, end.message, end.point);
            return job.put("state", JobFiles.End.CANCELLED.equals(end.state) ? "cancelled" : "unknown");
        }
        String path = files.readPath(id);
        if (path != null) return job.put("state", "done").put("progress", 1).put("path", new JSONObject(path));
        WorkInfo info = workInfo(id);
        if (info == null) return job.put("state", "unknown");
        switch (info.getState()) {
            case ENQUEUED:
            case BLOCKED:
                // Also where a track the system stopped waits to start again.
                return job.put("state", "queued");
            case RUNNING:
                return job.put("state", "running").put("progress", info.getProgress().getFloat(TrackWorker.KEY_PROGRESS, 0f));
            case SUCCEEDED: {
                // The worker's end is not in the files: they could not be written, or were removed.
                Data out = info.getOutputData();
                String reason = out.getString(TrackWorker.KEY_REASON);
                String message = out.getString(TrackWorker.KEY_MESSAGE);
                return failed(
                    job,
                    reason == null ? TrackRun.REASON_FAILED : reason,
                    message == null ? "The job's record is no longer kept" : message,
                    out.getInt(TrackWorker.KEY_POINT, -1)
                );
            }
            default:
                return failed(job, TrackRun.REASON_FAILED, "The system dropped the job", -1);
        }
    }
}
