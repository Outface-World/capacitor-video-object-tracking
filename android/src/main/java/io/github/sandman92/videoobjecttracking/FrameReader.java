package io.github.sandman92.videoobjecttracking;

import java.io.Closeable;
import java.io.IOException;

/**
 * Where {@link TrackRun} gets its frames: {@link FrameSource} on a phone,
 * synthetic frames under JUnit.
 */
interface FrameReader extends Closeable {
    /** The video can't be opened or decoded. */
    final class Unreadable extends IOException {

        Unreadable(String message) {
            super(message);
        }

        Unreadable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Opens the video a track reads. */
    interface Opener {
        FrameReader open() throws Unreadable;
    }

    interface Sink {
        /** Return false to stop reading. */
        boolean frame(LumaFrame frame) throws InterruptedException;
    }

    long durationUs();

    /** Width of a tracking frame as shown, pixels. */
    int width();

    int height();

    /**
     * Hand {@code sink} every frame shown from {@code fromUs} to {@code toUs}
     * inclusive, in order, skipping any less than {@code minGapUs} after the
     * last one handed over.
     */
    void decode(long fromUs, long toUs, long minGapUs, Sink sink) throws IOException, InterruptedException;

    @Override
    void close();
}
