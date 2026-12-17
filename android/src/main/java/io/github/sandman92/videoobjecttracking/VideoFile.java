package io.github.sandman92.videoobjecttracking;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import java.io.File;
import java.io.IOException;

/** The video a track reads, as {@code track()} names it: a path, a {@code file://} URL or a {@code content://} URI. */
final class VideoFile {

    private VideoFile() {}

    /** Point {@code extractor} at {@code video}. */
    static void open(Context context, String video, MediaExtractor extractor) throws IOException {
        if (video.regionMatches(true, 0, "content://", 0, 10)) {
            extractor.setDataSource(context, Uri.parse(video), null);
            return;
        }
        String path = video.regionMatches(true, 0, "file://", 0, 7) ? Uri.parse(video).getPath() : video;
        if (path == null || !new File(path).isFile()) throw new IOException("no such file");
        extractor.setDataSource(path);
    }

    /**
     * The file's duration (its longest track's), milliseconds, or null if the device can't open
     * it. Reads the container's header only.
     */
    static Double durationMs(Context context, String video) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            open(context, video, extractor);
            long longest = 0;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    longest = Math.max(longest, format.getLong(MediaFormat.KEY_DURATION));
                }
            }
            return longest > 0 ? longest / 1e3 : null;
        } catch (Exception unreadable) {
            return null;
        } finally {
            extractor.release();
        }
    }
}
