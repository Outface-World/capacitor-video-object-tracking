package io.github.sandman92.videoobjecttracking;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the plugin keeps on disk for its jobs, in one folder of the app's cache: a finished job's
 * path ({@code <id>.json}, written through {@code <id>.json.part}) and, for a job ended from
 * outside its worker, how it ended ({@code <id>.end}).
 *
 * <p>The end file is how {@code cancel()} and the start-frame check end a job without a
 * WorkManager cancel, which would also cancel the jobs queued behind it in the chain. The worker
 * reads it when its turn comes and before it keeps a path. Plain Java, so it runs under JUnit.
 */
final class JobFiles {

    /** How a job was ended from outside its worker. */
    static final class End {

        static final String CANCELLED = "cancelled";
        static final String FAILED = "failed";
        /** Released by {@code cancel()} after it ended: {@code getJob()} answers {@code unknown}. */
        static final String RELEASED = "released";

        final String state;
        /** For {@link #FAILED}. */
        final String reason;
        final String message;
        /** For nothing to follow on a point, which; else -1. */
        final int point;

        End(String state, String reason, String message, int point) {
            this.state = state;
            this.reason = reason;
            this.message = message;
            this.point = point;
        }

        static End of(String state) {
            return new End(state, null, null, -1);
        }
    }

    private final File dir;

    JobFiles(File dir) {
        this.dir = dir;
    }

    /** Only an id the plugin minted names a file. */
    static boolean isJobId(String id) {
        return id != null && id.matches("[0-9a-fA-F-]{36}");
    }

    File path(String id) {
        return new File(dir, id + ".json");
    }

    File part(String id) {
        return new File(dir, id + ".json.part");
    }

    private File endFile(String id) {
        return new File(dir, id + ".end");
    }

    /** Keep a finished path: whole, or not at all. */
    void keepPath(String id, String json) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File part = part(id);
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        if (!part.renameTo(path(id))) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw new IOException("could not keep the path");
        }
    }

    /** The finished path, or null if there is none. */
    String readPath(String id) throws IOException {
        File file = path(id);
        return file.isFile() ? read(file) : null;
    }

    void removePath(String id) {
        //noinspection ResultOfMethodCallIgnored
        path(id).delete();
        //noinspection ResultOfMethodCallIgnored
        part(id).delete();
    }

    void end(String id, End end) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        try {
            JSONObject json = new JSONObject().put("state", end.state);
            if (end.reason != null) json.put("reason", end.reason);
            if (end.message != null) json.put("message", end.message);
            if (end.point >= 0) json.put("point", end.point);
            File part = new File(dir, id + ".end.part");
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!part.renameTo(endFile(id))) throw new IOException("could not record how the job ended");
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    /** How the job was ended from outside its worker, or null if it was not. */
    End ended(String id) {
        File file = endFile(id);
        if (!file.isFile()) return null;
        try {
            JSONObject json = new JSONObject(read(file));
            return new End(
                json.getString("state"),
                json.optString("reason", null),
                json.optString("message", null),
                json.optInt("point", -1)
            );
        } catch (IOException | JSONException unreadable) {
            // Written whole or not at all, so this is a file somebody else damaged: the job is over either way.
            return End.of(End.RELEASED);
        }
    }

    /** Remove every file of a job not in {@code known}. */
    void prune(Set<String> known) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            int dot = name.indexOf('.');
            if (dot < 0 || !known.contains(name.substring(0, dot))) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private static String read(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) file.length());
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
