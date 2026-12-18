package io.github.sandman92.videoobjecttracking;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.Data;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.io.File;
import java.io.IOException;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Runs one track ({@link TrackRun}) under WorkManager. It never fails or cancels at WorkManager's
 * level: either would take the jobs queued behind it in the chain along. {@link JobFiles} records
 * how the job ended. {@code docs/how-it-works.md} → "Jobs on Android".
 */
public class TrackWorker extends Worker {

    static final String KEY_ID = "id";
    static final String KEY_VIDEO = "video";
    static final String KEY_START_TIME_US = "startTimeUs";
    static final String KEY_RANGE_START_US = "rangeStartUs";
    static final String KEY_RANGE_END_US = "rangeEndUs";
    /** {@code [x, y, width, height]} for a box, {@code [x0, y0, …]} for points, normalised. */
    static final String KEY_COORDS = "coords";
    static final String KEY_IS_BOX = "isBox";
    static final String KEY_STREAM = "stream";
    static final String KEY_TITLE = "title";
    /** {@link TrackEvents#PROCESS} of the process that took the request. */
    static final String KEY_PROCESS = "process";
    static final String KEY_PROGRESS = "progress";
    static final String KEY_OK = "ok";
    static final String KEY_REASON = "reason";
    static final String KEY_POINT = "point";
    static final String KEY_MESSAGE = "message";

    static final String TAG = "VideoObjectTracking";
    static final String DEFAULT_TITLE = "Tracking video";
    /** The jobs' folder, in the app's files that are not backed up. */
    static final String FOLDER = "video-object-tracking";
    private static final String CHANNEL = "video-object-tracking";
    private static final int NOTIFICATION_ID = 7302;
    /** Past this much footage to track, run as a foreground service. The device tests lower it. */
    static volatile double foregroundAfterSeconds = 60;
    /** Runs in all, the first included, before a track the system keeps stopping fails. */
    static final int MAX_ATTEMPTS = 3;

    /** Which run of the job this is, from 1. */
    private int run;
    private long lastProgressAt = 0;
    private double lastProgress = 0;

    public TrackWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    static JobFiles files(Context context) {
        return new JobFiles(new File(context.getNoBackupFilesDir(), FOLDER));
    }

    /** The job has ended: give up the access to its video kept for it, unless another job keeps it. */
    static void forgetAccess(Context context, JobFiles files, String id) {
        String uri = files.forgetAccess(id);
        if (uri != null) VideoFile.releaseAccess(context, uri);
    }

    /** The API's {@code TrackFailure}. */
    static String failureJson(String reason, String message, int point) {
        try {
            JSONObject failure = new JSONObject().put("reason", reason).put("message", message);
            if (point >= 0) failure.put("point", point);
            return failure.toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Result result(boolean ok) {
        return Result.success(new Data.Builder().putBoolean(KEY_OK, ok).build());
    }

    /** Record the job as failed and say so. The caller holds {@link TrackEvents#ORDER} and has found the job not ended. */
    private Result fail(JobFiles files, String id, String reason, int point, String message) {
        String said = message == null ? reason : message;
        Log.w(TAG, "track " + id + " failed: " + reason + (point >= 0 ? " (point " + point + ")" : "") + ": " + said);
        try {
            files.end(id, new JobFiles.End(JobFiles.End.FAILED, reason, said, point));
        } catch (IOException unrecorded) {
            Log.w(TAG, "track " + id + ": could not record the failure", unrecorded);
        }
        forgetAccess(getApplicationContext(), files, id);
        TrackEvents.end(id, "failed", lastProgress, failureJson(reason, said, point));
        // Read only where the failure could not be recorded.
        Data.Builder data = new Data.Builder().putBoolean(KEY_OK, false).putString(KEY_REASON, reason).putString(KEY_MESSAGE, said);
        if (point >= 0) data.putInt(KEY_POINT, point);
        return Result.success(data.build());
    }

    private Result stoppedTooOften(JobFiles files, String id) {
        return fail(files, id, TrackRun.REASON_FAILED, -1, "The system stopped the track " + MAX_ATTEMPTS + " times");
    }

    /** Ended with no path, as {@link JobFiles} says: nothing to run and nothing to send. */
    private Result ended(JobFiles files, String id) {
        TrackEvents.over(id, run);
        forgetAccess(getApplicationContext(), files, id);
        return result(false);
    }

    /** The app's access to the video ended with the process that took the request: the job is dropped. */
    private Result dropped(JobFiles files, String id) {
        Log.w(TAG, "track " + id + " dropped: the app's access to its video ended with the app's process");
        try {
            files.end(id, JobFiles.End.of(JobFiles.End.RELEASED));
        } catch (IOException unrecorded) {
            Log.w(TAG, "track " + id + ": could not record the drop", unrecorded);
        }
        forgetAccess(getApplicationContext(), files, id);
        TrackEvents.end(id, "unknown", 0, null);
        return result(false);
    }

    /** What this run returns when the job needs no run, or null. The caller holds {@link TrackEvents#ORDER}. */
    private Result settled(JobFiles files, String id) {
        if (files.ended(id) != null) return ended(files, id);
        // Done by a run the system stopped as it ended: WorkManager dropped that run's result.
        if (files.hasPath(id)) return result(true);
        // The last run allowed was stopped and is still at a frame: it has not said so yet.
        if (TrackEvents.speaker(id) >= MAX_ATTEMPTS) return stoppedTooOften(files, id);
        return null;
    }

    /**
     * What this run returns when it may not end the job, or null: the job was ended from outside,
     * or a later run speaks for it. The caller holds {@link TrackEvents#ORDER}.
     */
    private Result silenced(JobFiles files, String id) {
        if (files.ended(id) != null) return ended(files, id);
        if (!TrackEvents.speaks(id, run)) return result(false);
        return null;
    }

    @NonNull
    @Override
    public Result doWork() {
        Data input = getInputData();
        Context context = getApplicationContext();
        String id = String.valueOf(input.getString(KEY_ID));
        JobFiles files = files(context);
        String video = String.valueOf(input.getString(KEY_VIDEO));
        run = getRunAttemptCount() + 1;
        synchronized (TrackEvents.ORDER) {
            Result settled = settled(files, id);
            if (settled != null) return settled;
        }
        // Asked with ORDER free: every call of the plugin waits for ORDER, and a provider can be slow to answer.
        boolean accessEnded = !TrackEvents.PROCESS.equals(input.getString(KEY_PROCESS)) && VideoFile.accessEnded(context, video);
        synchronized (TrackEvents.ORDER) {
            Result settled = settled(files, id);
            if (settled != null) return settled;
            if (accessEnded) return dropped(files, id);
            TrackEvents.begin(id, run);
        }
        boolean isBox = input.getBoolean(KEY_IS_BOX, false);
        boolean stream = input.getBoolean(KEY_STREAM, false);
        float[] coords = input.getFloatArray(KEY_COORDS);
        TrackRun track = new TrackRun(
            () -> new FrameSource(context, video),
            coords,
            isBox,
            input.getLong(KEY_START_TIME_US, 0),
            input.getLong(KEY_RANGE_START_US, 0),
            input.getLong(KEY_RANGE_END_US, Long.MAX_VALUE),
            TrackRun.BUFFER_BYTES
        );
        long began = System.currentTimeMillis();
        try {
            TrackPath path = track.run(
                new TrackRun.Listener() {
                    @Override
                    public boolean stopped() {
                        return isStopped() || !TrackEvents.speaks(id, run);
                    }

                    @Override
                    public void progress(double done) {
                        report(id, done);
                    }

                    @Override
                    public void started(double seconds) {
                        if (seconds > foregroundAfterSeconds) goForeground(input.getString(KEY_TITLE));
                    }

                    @Override
                    public void rows(boolean forward, List<TrackRow> batch) {
                        if (!stream) return;
                        TrackEvents.rows(id, run, forward, TrackRow.json(batch), batch.get(batch.size() - 1).timeUs / 1e3);
                    }
                }
            );
            String json = path.toJson();
            synchronized (TrackEvents.ORDER) {
                Result silenced = silenced(files, id);
                if (silenced != null) return silenced;
                // Kept even if the system has stopped this run: the path is whole, and the next run finds it.
                files.keepPath(id, json);
                forgetAccess(context, files, id);
                TrackEvents.end(id, "done", 1, null);
            }
            Log.i(
                TAG,
                "track " +
                    id +
                    " " +
                    (isBox ? "box" : coords.length / 2 + " points") +
                    " " +
                    track.startUs / 1000 +
                    "–" +
                    track.endUs / 1000 +
                    " ms from " +
                    track.seedPts / 1000 +
                    " ms at " +
                    track.width +
                    "x" +
                    track.height +
                    " in " +
                    (System.currentTimeMillis() - began) +
                    " ms (forward " +
                    track.forwardMs +
                    ", back " +
                    track.backMs +
                    ", read back to " +
                    track.earliestReadUs / 1000 +
                    " ms)"
            );
            return result(true);
        } catch (TrackRun.Failure failure) {
            synchronized (TrackEvents.ORDER) {
                Result silenced = silenced(files, id);
                return silenced != null ? silenced : fail(files, id, failure.reason, failure.point, failure.getMessage());
            }
        } catch (TrackRun.Stopped | InterruptedException stopped) {
            synchronized (TrackEvents.ORDER) {
                Result silenced = silenced(files, id);
                if (silenced != null) return silenced;
                if (run >= MAX_ATTEMPTS) return stoppedTooOften(files, id);
                TrackEvents.over(id, run);
                TrackEvents.progress(id, "queued", 0, null);
            }
            return Result.retry();
        } catch (Throwable error) {
            // Also an Error: thrown out of here, it would fail the chain and the jobs queued behind this one.
            synchronized (TrackEvents.ORDER) {
                Result silenced = silenced(files, id);
                return silenced != null ? silenced : fail(files, id, TrackRun.REASON_FAILED, -1, String.valueOf(error.getMessage()));
            }
        }
    }

    /**
     * Promote to a foreground service, so a long track isn't stopped after
     * ten minutes. Android refuses this from the background; the track then
     * carries on as ordinary work.
     */
    private void goForeground(String title) {
        Context context = getApplicationContext();
        String shown = title == null ? DEFAULT_TITLE : title;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(new NotificationChannel(CHANNEL, DEFAULT_TITLE, NotificationManager.IMPORTANCE_LOW));
        }
        Notification notification = new NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle(shown)
            .setProgress(100, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .build();
        ForegroundInfo info;
        if (Build.VERSION.SDK_INT >= 35) {
            info = new ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info = new ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            info = new ForegroundInfo(NOTIFICATION_ID, notification);
        }
        try {
            setForegroundAsync(info).get();
        } catch (Exception refused) {
            Log.w(TAG, "track could not go foreground", refused);
        }
    }

    /** Progress, 0–1, at most every 200 ms. */
    private void report(String id, double progress) {
        long now = System.currentTimeMillis();
        if (now - lastProgressAt < 200 || !TrackEvents.speaks(id, run)) return;
        lastProgressAt = now;
        lastProgress = Math.max(0, Math.min(1, progress));
        setProgressAsync(new Data.Builder().putFloat(KEY_PROGRESS, (float) lastProgress).build());
        TrackEvents.running(id, run, lastProgress);
    }
}
