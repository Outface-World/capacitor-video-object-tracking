package io.github.sandman92.videoobjecttracking;

import java.util.Random;

/**
 * The generated test scene: a textured square moving at known positions over a textured
 * background that moves another way. The unit tests track its frames as they are; the on-device
 * tests encode them into a video file first. {@code KnownMotion.swift} draws the same scene for
 * the iOS tests.
 */
final class KnownMotion {

    /** The scene as displayed, pixels. */
    final int width;
    final int height;
    /** The square's side, pixels. */
    final int side;
    final int frames;
    final double fps;

    private final float[] background;
    private final int backgroundWidth;
    private final int backgroundHeight;
    private final float[] subject;
    /** Pixels a frame. */
    private final float backgroundDx;
    private final float backgroundDy;
    private final float startX;
    private final float startY;
    private final float subjectDx;
    private final float subjectDy;

    /** A {@code width × height} scene of {@code frames} frames, the square crossing most of it. */
    KnownMotion(int width, int height, int frames, double fps) {
        this.width = width;
        this.height = height;
        this.frames = frames;
        this.fps = fps;
        int shortSide = Math.min(width, height);
        side = Math.max(16, shortSide / 4);
        // The background drifts a quarter of the short side over the clip, down and to the left.
        backgroundDx = (-0.25f * shortSide) / frames;
        backgroundDy = (0.1f * shortSide) / frames;
        int margin = (int) Math.ceil(0.25f * shortSide) + 2;
        backgroundWidth = width + 2 * margin;
        backgroundHeight = height + 2 * margin;
        background = texture(7, backgroundWidth, backgroundHeight, Math.max(4, shortSide / 30));
        subject = texture(11, side, side, Math.max(3, shortSide / 45));
        // The square goes from the left third to the right third, and a little down.
        startX = 0.2f * width;
        startY = 0.35f * height;
        subjectDx = (0.6f * width) / frames - (float) side / frames;
        subjectDy = (0.2f * height) / frames;
    }

    /** A smooth random texture: a coarse grid of brightnesses, interpolated. */
    static float[] texture(long seed, int w, int h, int cell) {
        Random random = new Random(seed);
        int cols = w / cell + 2;
        int rows = h / cell + 2;
        float[] grid = new float[cols * rows];
        for (int i = 0; i < grid.length; i++) grid[i] = 30 + random.nextInt(196);
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out[y * w + x] = bilinear(grid, cols, rows, (float) x / cell, (float) y / cell);
            }
        }
        return out;
    }

    private static float bilinear(float[] img, int w, int h, float x, float y) {
        x = Math.max(0, Math.min(w - 1.001f, x));
        y = Math.max(0, Math.min(h - 1.001f, y));
        int x0 = (int) x;
        int y0 = (int) y;
        float fx = x - x0;
        float fy = y - y0;
        float top = img[y0 * w + x0] * (1 - fx) + img[y0 * w + x0 + 1] * fx;
        float bottom = img[(y0 + 1) * w + x0] * (1 - fx) + img[(y0 + 1) * w + x0 + 1] * fx;
        return top * (1 - fy) + bottom * fy;
    }

    /** The square's left edge on {@code frame}, pixels. */
    float left(int frame) {
        return startX + subjectDx * frame;
    }

    float top(int frame) {
        return startY + subjectDy * frame;
    }

    /** The square's centre on {@code frame}, as a fraction of the frame's width. */
    double centreX(int frame) {
        return (left(frame) + side / 2.0) / width;
    }

    double centreY(int frame) {
        return (top(frame) + side / 2.0) / height;
    }

    /** The frame nearest {@code timeUs}. */
    int frameAt(long timeUs) {
        return (int) Math.max(0, Math.min(frames - 1, Math.round((timeUs * fps) / 1e6)));
    }

    long timeUs(int frame) {
        return Math.round((frame * 1e6) / fps);
    }

    /** The brightness of {@code frame} as displayed, row-major, one byte a pixel. */
    byte[] luma(int frame) {
        byte[] out = new byte[width * height];
        int margin = (backgroundWidth - width) / 2;
        float bx = margin - backgroundDx * frame;
        float by = margin - backgroundDy * frame;
        float left = left(frame);
        float top = top(frame);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float sx = x - left;
                float sy = y - top;
                float value;
                if (sx >= 0 && sy >= 0 && sx <= side - 1 && sy <= side - 1) {
                    value = bilinear(subject, side, side, sx, sy);
                } else {
                    value = bilinear(background, backgroundWidth, backgroundHeight, x + bx, y + by);
                }
                out[y * width + x] = (byte) Math.round(value);
            }
        }
        return out;
    }
}
