package io.github.sandman92.videoobjecttracking;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.res.AssetFileDescriptor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import java.io.File;
import java.io.IOException;

/** The video a track reads, as {@code track()} names it: a path, a {@code file://} URL or a {@code content://} URI. */
final class VideoFile {

    private VideoFile() {}

    static boolean isContent(String video) {
        return video.regionMatches(true, 0, "content://", 0, 10);
    }

    /** Point {@code extractor} at {@code video}. */
    static void open(Context context, String video, MediaExtractor extractor) throws IOException {
        if (isContent(video)) {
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

    /**
     * The video's frame as displayed, {@code [width, height]} after its rotation, or null if the
     * device can't open it. Reads the container's header only.
     */
    static int[] shownSize(Context context, String video) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            open(context, video, extractor);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                int width = format.getInteger(MediaFormat.KEY_WIDTH);
                int height = format.getInteger(MediaFormat.KEY_HEIGHT);
                int rotation = format.containsKey(MediaFormat.KEY_ROTATION) ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
                return Math.floorMod(rotation, 180) == 90 ? new int[] { height, width } : new int[] { width, height };
            }
            return null;
        } catch (Exception unreadable) {
            return null;
        } finally {
            extractor.release();
        }
    }

    /**
     * Keep the app's read access to a content URI past the end of its process, where the URI
     * offers that. False when it does not, or when the app keeps the access already: that
     * access is the app's own and is not the plugin's to give up.
     */
    static boolean keepAccess(Context context, String video) {
        Uri uri = Uri.parse(video);
        ContentResolver resolver = context.getContentResolver();
        for (UriPermission kept : resolver.getPersistedUriPermissions()) {
            if (kept.isReadPermission() && kept.getUri().equals(uri)) return false;
        }
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return true;
        } catch (SecurityException notOffered) {
            return false;
        }
    }

    /** Give up access that {@link #keepAccess} took. */
    static void releaseAccess(Context context, String video) {
        try {
            context.getContentResolver().releasePersistableUriPermission(Uri.parse(video), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException alreadyGone) {
            // Nothing is kept to give up.
        }
    }

    /** Whether the app's access to a content URI has ended: its provider refuses to open it. */
    static boolean accessEnded(Context context, String video) {
        if (!isContent(video)) return false;
        try (AssetFileDescriptor opened = context.getContentResolver().openAssetFileDescriptor(Uri.parse(video), "r")) {
            return false;
        } catch (SecurityException refused) {
            return true;
        } catch (Exception other) {
            // Not a matter of access: the run reports it.
            return false;
        }
    }
}
