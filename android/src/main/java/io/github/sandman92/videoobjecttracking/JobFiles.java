package io.github.sandman92.videoobjecttracking;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the plugin keeps on disk for its jobs, in a folder the system does not clear: a finished
 * job's path, how a job with no path ended, the video access kept for a job, the label of
 * the detection a job tracks, and how a job finds its subject again. Plain Java, so
 * it runs under JUnit. {@code docs/how-it-works.md} → "Jobs on Android".
 */
final class JobFiles {

    /** How a job with no path ended. */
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

    private File accessFile(String id) {
        return new File(dir, id + ".access");
    }

    private File labelFile(String id) {
        return new File(dir, id + ".label");
    }

    private File findFile(String id) {
        return new File(dir, id + ".find");
    }

    /** Keep a finished path: whole, or not at all. */
    void keepPath(String id, String json) throws IOException {
        write(path(id), json, "could not keep the path");
    }

    /** Whether the job is done: its path is kept. */
    boolean hasPath(String id) {
        return path(id).isFile();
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
        try {
            JSONObject json = new JSONObject().put("state", end.state);
            if (end.reason != null) json.put("reason", end.reason);
            if (end.message != null) json.put("message", end.message);
            if (end.point >= 0) json.put("point", end.point);
            write(endFile(id), json.toString(), "could not record how the job ended");
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    /** How the job ended with no path, or null if it has not. */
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

    /** Job {@code id} tracks a detection with this label. */
    void noteLabel(String id, String label) throws IOException {
        write(labelFile(id), label, "could not record the label");
    }

    /** The label of the detection job {@code id} tracks, or null. */
    String label(String id) {
        return readOrNull(labelFile(id));
    }

    void removeLabel(String id) {
        //noinspection ResultOfMethodCallIgnored
        labelFile(id).delete();
    }

    /**
     * Job {@code id} finds its subject again as {@code record} says: the model's id, the options
     * that loaded it ({@code model}), the request's own label for a detection, the threshold and
     * the limit ({@code maxGapUs}, absent for none).
     */
    void noteFindAgain(String id, JSONObject record) throws IOException {
        write(findFile(id), record.toString(), "could not record find-again");
    }

    /** How job {@code id} finds its subject again, with {@code off} and {@code message} once it is off; null for none. */
    JSONObject findAgain(String id) {
        String text = readOrNull(findFile(id));
        if (text == null) return null;
        try {
            return new JSONObject(text);
        } catch (JSONException unreadable) {
            return null;
        }
    }

    /** Find-again is off for the rest of job {@code id}. */
    void findAgainOff(String id, String reason, String message) throws IOException {
        JSONObject record = findAgain(id);
        if (record == null || record.has("off")) return;
        try {
            noteFindAgain(id, record.put("off", reason).put("message", message));
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    void removeFindAgain(String id) {
        //noinspection ResultOfMethodCallIgnored
        findFile(id).delete();
    }

    /** The API's {@code FindAgainState} for a find-again record. */
    static JSONObject findAgainState(JSONObject record) {
        try {
            JSONObject state = new JSONObject().put("on", !record.has("off"));
            if (record.has("off")) state.put("off", record.getString("off")).put("message", record.optString("message", ""));
            return state;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The plugin keeps the app's access to the content URI {@code uri} for job {@code id}. */
    void noteAccess(String id, String uri) throws IOException {
        write(accessFile(id), uri, "could not record the kept access");
    }

    /** Whether the plugin keeps access to {@code uri} for any job. */
    boolean accessNoted(String uri) {
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File file : files) {
            if (file.getName().endsWith(".access") && uri.equals(readOrNull(file))) return true;
        }
        return false;
    }

    /** Job {@code id} needs its video no more. Returns the URI to give up, when no other job keeps it. */
    String forgetAccess(String id) {
        File file = accessFile(id);
        String uri = readOrNull(file);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        return uri == null || accessNoted(uri) ? null : uri;
    }

    /**
     * Remove what no job needs: part-written files, a released job's files once it is not in
     * {@code held}, the label and find-again record of a job nothing else is kept for, and the access of a job that has
     * ended or is not in {@code held}. Returns
     * the URIs to give up. The caller holds {@link TrackEvents#ORDER}: no file is being written.
     */
    List<String> prune(Set<String> held) {
        List<String> free = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) return free;
        Set<String> ids = new TreeSet<>();
        for (File file : files) {
            String name = file.getName();
            int dot = name.indexOf('.');
            String id = dot < 0 ? null : name.substring(0, dot);
            if (!isJobId(id) || name.endsWith(".part")) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            } else {
                ids.add(id);
            }
        }
        for (String id : ids) {
            End end = ended(id);
            if (!held.contains(id) && end != null && End.RELEASED.equals(end.state)) {
                removePath(id);
                removeLabel(id);
                removeFindAgain(id);
                //noinspection ResultOfMethodCallIgnored
                endFile(id).delete();
            } else if (!held.contains(id) && end == null && !hasPath(id)) {
                removeLabel(id);
                removeFindAgain(id);
            }
            if (!held.contains(id) || end != null || hasPath(id)) {
                String uri = forgetAccess(id);
                if (uri != null) free.add(uri);
            }
        }
        return free;
    }

    /** Written whole or not at all. */
    private void write(File file, String text, String failure) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File part = new File(dir, file.getName() + ".part");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            if (!part.renameTo(file)) throw new IOException(failure);
        } catch (IOException notWritten) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw notWritten;
        }
    }

    private static String readOrNull(File file) {
        try {
            return file.isFile() ? read(file) : null;
        } catch (IOException unreadable) {
            return null;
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
