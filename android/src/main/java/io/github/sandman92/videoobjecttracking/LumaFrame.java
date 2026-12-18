package io.github.sandman92.videoobjecttracking;

/**
 * One decoded frame's brightness, scaled down and turned upright, which is
 * all the tracker looks at. Row-major, one byte a
 * pixel, {@code width × height}.
 */
final class LumaFrame {

    final int width;
    final int height;
    final byte[] data;
    /** Presentation time, microseconds. */
    final long timeUs;

    LumaFrame(int width, int height, byte[] data, long timeUs) {
        if (data.length != width * height) throw new IllegalArgumentException("size");
        this.width = width;
        this.height = height;
        this.data = data;
        this.timeUs = timeUs;
    }
}
