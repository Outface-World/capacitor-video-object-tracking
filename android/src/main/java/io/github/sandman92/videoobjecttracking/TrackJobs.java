package io.github.sandman92.videoobjecttracking;

import android.content.Context;
import android.util.Log;
import androidx.work.BackoffPolicy;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * The tracks the app has asked for: start one, read its job, cancel it. {@link VideoObjectTrackingPlugin}
 * calls it; it reports through {@link TrackEvents}.
 *
 * <p>Each track is a WorkManager job ({@link TrackWorker}) appended to one chain, so tracks run
 * one at a time and a job outlives the app's process. A job ended from outside its worker
 * ({@code cancel()}, or the start-frame check finding nothing to follow) is recorded in
 * {@link JobFiles} rather than cancelled in WorkManager, which would cancel the jobs queued
 * behind it too.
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

    /** Queue a track. Returns its job id once WorkManager holds it, so a read straight after finds the job. */
    synchronized String add(TrackRequest request) throws Exception {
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
                    .putBoolean(TrackWorker.KEY_STREAM, request.stream)
                    .putString(TrackWorker.KEY_TITLE, request.notificationTitle)
                    .build()
            )
            .build();
        WorkManager.getInstance(context).beginUniqueWork(CHAIN, ExistingWorkPolicy.APPEND_OR_REPLACE, job).enqueue().getResult().get();
        seedChecks.begin(id);
        checks.execute(() ->
            seedChecks.run(id, this::started, () ->
                new TrackRun(
                    () -> new FrameSource(context, request.video),
                    request.coords,
                    request.isBox,
                    request.startTimeUs,
                    request.rangeStartUs,
                    request.rangeEndUs,
                    TrackRun.BUFFER_BYTES
                ).check()
            )
        );
        TrackEvents.progress(id, "queued", 0, null);
        return id;
    }

    /**
     * Stop a queued or running track, which leaves it {@code cancelled}; release one that has
     * ended, which leaves it {@code unknown}. Nothing for an id that is not known.
     */
    synchronized void cancel(String id) throws Exception {
        String state = job(id).getString("state");
        if ("queued".equals(state) || "running".equals(state)) {
            files.end(id, JobFiles.End.of(JobFiles.End.CANCELLED));
            TrackEvents.stop(id);
            seedChecks.forget(id);
            // After the end is recorded: a worker keeping its path now removes it itself.
            files.removePath(id);
            TrackEvents.progress(id, "cancelled", 0, null);
        } else if (!"unknown".equals(state)) {
            files.end(id, JobFiles.End.of(JobFiles.End.RELEASED));
            files.removePath(id);
        }
    }

    /** The start-frame check found nothing to follow: the job fails now, queued or running. */
    private synchronized void failFromCheck(String id, TrackRun.Failure failure) {
        try {
            String state = job(id).getString("state");
            if (!"queued".equals(state) && !"running".equals(state)) return;
            files.end(id, new JobFiles.End(JobFiles.End.FAILED, failure.reason, failure.getMessage(), failure.point));
            TrackEvents.stop(id);
            Log.w(TAG, "track " + id + " failed at the start-frame check: " + failure.getMessage());
            TrackEvents.progress(id, "failed", 0, TrackWorker.failureJson(failure.reason, failure.getMessage(), failure.point));
        } catch (Exception error) {
            Log.w(TAG, "track " + id + ": could not record the start-frame check", error);
        }
    }

    /** Remove the files of jobs WorkManager no longer holds: it drops a finished job's record after about a day. */
    synchronized void prune() {
        try {
            Set<String> known = new HashSet<>();
            for (WorkInfo info : WorkManager.getInstance(context).getWorkInfosByTag(CHAIN).get()) {
                for (String tag : info.getTags()) {
                    if (tag.startsWith(JOB_TAG)) known.add(tag.substring(JOB_TAG.length()));
                }
            }
            files.prune(known);
        } catch (Exception error) {
            Log.w(TAG, "could not clear old jobs' files", error);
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
    synchronized JSONObject job(String id) throws Exception {
        JSONObject job = new JSONObject().put("jobId", id).put("progress", 0);
        if (!JobFiles.isJobId(id)) return job.put("state", "unknown");
        JobFiles.End end = files.ended(id);
        if (end != null) {
            if (JobFiles.End.FAILED.equals(end.state)) return failed(job, end.reason, end.message, end.point);
            return job.put("state", JobFiles.End.CANCELLED.equals(end.state) ? "cancelled" : "unknown");
        }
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
                Data out = info.getOutputData();
                String path = out.getBoolean(TrackWorker.KEY_OK, false) ? files.readPath(id) : null;
                if (path != null) return job.put("state", "done").put("progress", 1).put("path", new JSONObject(path));
                String reason = out.getString(TrackWorker.KEY_REASON);
                String message = out.getString(TrackWorker.KEY_MESSAGE);
                return failed(
                    job,
                    reason == null ? TrackRun.REASON_FAILED : reason,
                    message == null ? "The finished path is no longer kept" : message,
                    out.getInt(TrackWorker.KEY_POINT, -1)
                );
            }
            default:
                return failed(job, TrackRun.REASON_FAILED, "The system dropped the job", -1);
        }
    }
}
