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
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Runs one track ({@link TrackRun}) under WorkManager: on the device, off the main thread, with
 * no network.
 *
 * <p>WorkManager keeps a track going while the app is in the background and, if the system stops
 * it, starts it again by itself, from the beginning. The path is kept only once both directions
 * are done, so a stopped or cancelled track never leaves part of a path for
 * {@link VideoObjectTrackingPlugin} to report as finished.
 *
 * <p>An ordinary worker gets about ten minutes before WorkManager stops it. A track over more
 * than {@link #FOREGROUND_AFTER_SECONDS} of footage promotes itself to WorkManager's foreground
 * service first (media processing on Android 15, data sync before), with a notification while it
 * runs, so a long range can finish. One the system stops anyway is started again at most
 * {@link #MAX_ATTEMPTS} times in all, then fails, so it never loops for ever.
 *
 * <p>The worker never fails or cancels at WorkManager's level: the jobs are one chain, and
 * either would take the jobs queued behind it along. A job ended from outside is in
 * {@link JobFiles}.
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
    static final String KEY_PROGRESS = "progress";
    static final String KEY_OK = "ok";
    static final String KEY_REASON = "reason";
    static final String KEY_POINT = "point";
    static final String KEY_MESSAGE = "message";

    static final String TAG = "VideoObjectTracking";
    static final String DEFAULT_TITLE = "Tracking video";
    private static final String CHANNEL = "video-object-tracking";
    private static final int NOTIFICATION_ID = 7302;
    /** Past this much footage to track, run as a foreground service. */
    static final double FOREGROUND_AFTER_SECONDS = 60;
    /** Runs in all, the first included, before a track the system keeps stopping fails. */
    static final int MAX_ATTEMPTS = 3;

    private long lastProgressAt = 0;
    private double lastProgress = 0;

    public TrackWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    static JobFiles files(Context context) {
        return new JobFiles(new File(context.getCacheDir(), "video-object-tracking"));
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

    private Result failure(String id, String reason, int point, String message) {
        // Already ended from outside: that answer stands.
        if (TrackEvents.stopAsked(id)) return ended(id);
        String said = message == null ? reason : message;
        Log.w(TAG, "track " + id + " failed: " + reason + (point >= 0 ? " (point " + point + ")" : "") + ": " + said);
        TrackEvents.progress(id, "failed", lastProgress, failureJson(reason, said, point));
        Data.Builder data = new Data.Builder().putBoolean(KEY_OK, false).putString(KEY_REASON, reason).putString(KEY_MESSAGE, said);
        if (point >= 0) data.putInt(KEY_POINT, point);
        return Result.success(data.build());
    }

    /** Ended from outside (cancelled, or failed by the start-frame check): {@link JobFiles} says how. */
    private Result ended(String id) {
        TrackEvents.stopped(id);
        return Result.success(new Data.Builder().putBoolean(KEY_OK, false).build());
    }

    @NonNull
    @Override
    public Result doWork() {
        Data input = getInputData();
        Context context = getApplicationContext();
        String id = String.valueOf(input.getString(KEY_ID));
        JobFiles files = files(context);
        if (files.ended(id) != null) return ended(id);
        String video = String.valueOf(input.getString(KEY_VIDEO));
        boolean isBox = input.getBoolean(KEY_IS_BOX, false);
        boolean stream = input.getBoolean(KEY_STREAM, false);
        float[] coords = input.getFloatArray(KEY_COORDS);
        int attempt = getRunAttemptCount() + 1;
        TrackRun run = new TrackRun(
            () -> new FrameSource(context, video),
            coords,
            isBox,
            input.getLong(KEY_START_TIME_US, 0),
            input.getLong(KEY_RANGE_START_US, 0),
            input.getLong(KEY_RANGE_END_US, Long.MAX_VALUE),
            TrackRun.BUFFER_BYTES
        );
        long began = System.currentTimeMillis();
        TrackEvents.progress(id, "running", 0, null);
        try {
            TrackPath path = run.run(
                new TrackRun.Listener() {
                    @Override
                    public boolean stopped() {
                        return isStopped() || TrackEvents.stopAsked(id);
                    }

                    @Override
                    public void progress(double done) {
                        report(id, done);
                    }

                    @Override
                    public void started(double seconds) {
                        if (seconds > FOREGROUND_AFTER_SECONDS) goForeground(input.getString(KEY_TITLE));
                    }

                    @Override
                    public void rows(boolean forward, List<TrackRow> batch) {
                        if (!stream) return;
                        TrackEvents.rows(id, attempt, forward, TrackRow.json(batch), batch.get(batch.size() - 1).timeUs / 1e3);
                    }
                }
            );
            files.keepPath(id, path.toJson());
            // Ended while the path was being written: cancel may already have looked for the file.
            if (files.ended(id) != null) {
                files.removePath(id);
                return ended(id);
            }
            if (isStopped()) {
                files.removePath(id);
                return Result.retry();
            }
            Log.i(
                TAG,
                "track " +
                    id +
                    " " +
                    (isBox ? "box" : coords.length / 2 + " points") +
                    " " +
                    run.startUs / 1000 +
                    "–" +
                    run.endUs / 1000 +
                    " ms from " +
                    run.seedPts / 1000 +
                    " ms at " +
                    run.width +
                    "x" +
                    run.height +
                    " in " +
                    (System.currentTimeMillis() - began) +
                    " ms (forward " +
                    run.forwardMs +
                    ", back " +
                    run.backMs +
                    ", read back to " +
                    run.earliestReadUs / 1000 +
                    " ms)"
            );
            TrackEvents.progress(id, "done", 1, null);
            return Result.success(new Data.Builder().putBoolean(KEY_OK, true).build());
        } catch (TrackRun.Failure failure) {
            return failure(id, failure.reason, failure.point, failure.getMessage());
        } catch (TrackRun.Stopped | InterruptedException stopped) {
            if (TrackEvents.stopAsked(id) || files.ended(id) != null) return ended(id);
            if (attempt >= MAX_ATTEMPTS) {
                return failure(id, TrackRun.REASON_FAILED, -1, "The system stopped the track " + MAX_ATTEMPTS + " times");
            }
            lastProgress = 0;
            TrackEvents.progress(id, "queued", 0, null);
            return Result.retry();
        } catch (Throwable error) {
            // Also an Error: thrown out of here, it would fail the chain and the jobs queued behind this one.
            return failure(id, TrackRun.REASON_FAILED, -1, String.valueOf(error.getMessage()));
        } finally {
            File part = files.part(id);
            if (part.exists() && !part.delete()) Log.w(TAG, "track: could not remove " + part);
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
        if (now - lastProgressAt < 200) return;
        lastProgressAt = now;
        lastProgress = Math.max(0, Math.min(1, progress));
        setProgressAsync(new Data.Builder().putFloat(KEY_PROGRESS, (float) lastProgress).build());
        TrackEvents.progress(id, "running", lastProgress, null);
    }
}
