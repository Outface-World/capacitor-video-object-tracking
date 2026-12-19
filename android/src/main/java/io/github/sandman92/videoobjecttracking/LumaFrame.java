package io.github.sandman92.videoobjecttracking;

/**
 * One decoded frame's brightness, scaled down and turned upright, which is all the tracker looks
 * at. Row-major, one byte a pixel, {@code width × height}. A track that finds its subject again
 * also gets the frame's colour, scaled and turned the same way: blue and red difference planes of
 * half the width and height, rounded up.
 */
final class LumaFrame {

    final int width;
    final int height;
    final byte[] data;
    /** Presentation time, microseconds. */
    final long timeUs;
    /** Null for brightness alone. */
    final byte[] u;
    final byte[] v;
    /** How the planes become RGB; null for brightness alone. */
    final Letterbox.Matrix matrix;

    LumaFrame(int width, int height, byte[] data, long timeUs) {
        this(width, height, data, timeUs, null, null, null);
    }

    LumaFrame(int width, int height, byte[] data, long timeUs, byte[] u, byte[] v, Letterbox.Matrix matrix) {
        if (data.length != width * height) throw new IllegalArgumentException("size");
        if (u != null && (v == null || u.length != chromaWidth(width) * chromaHeight(height) || v.length != u.length)) {
            throw new IllegalArgumentException("chroma size");
        }
        this.width = width;
        this.height = height;
        this.data = data;
        this.timeUs = timeUs;
        this.u = u;
        this.v = v;
        this.matrix = matrix;
    }

    static int chromaWidth(int width) {
        return (width + 1) / 2;
    }

    static int chromaHeight(int height) {
        return (height + 1) / 2;
    }

    /** Bytes held: what a backwards piece counts against its memory. */
    long bytes() {
        return data.length + (u == null ? 0 : 2L * u.length);
    }

    /** The frame as a model's input, for {@link Letterbox#fill}. Only for a frame with colour. */
    Letterbox.Yuv yuv() {
        int cw = chromaWidth(width);
        return new Letterbox.Yuv(width, height, data, width, 1, u, v, cw, 1, 0, 0, matrix);
    }
}
