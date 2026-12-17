package io.github.sandman92.videoobjecttracking;

/**
 * Pyramidal Lucas–Kanade optical flow, the tracker's one primitive: where a
 * small patch of one frame went in the next.
 *
 * Written out here rather than taken from a library: Android has no
 * platform tracker that starts from a box or a point, and the libraries that
 * have one add tens of megabytes to the app for what is a few hundred lines.
 * Plain Java with no Android types, so it runs under JUnit.
 *
 * Coordinates are pixels of level 0, the frame as decoded for tracking.
 */
final class OpticalFlow {

    /** Pyramid levels, level 0 included. At 360 px on the short side the top is 90 px. */
    static final int LEVELS = 3;
    private static final int MAX_ITERATIONS = 20;
    private static final float EPSILON = 0.03f;

    private OpticalFlow() {}

    /** A frame and its halvings, as floats. */
    static final class Pyramid {

        final int[] widths = new int[LEVELS];
        final int[] heights = new int[LEVELS];
        final float[][] levels = new float[LEVELS][];
        final long timeUs;

        Pyramid(LumaFrame frame) {
            timeUs = frame.timeUs;
            int w = frame.width;
            int h = frame.height;
            float[] base = new float[w * h];
            for (int i = 0; i < base.length; i++) base[i] = frame.data[i] & 0xff;
            widths[0] = w;
            heights[0] = h;
            levels[0] = base;
            for (int l = 1; l < LEVELS; l++) {
                int pw = widths[l - 1];
                int ph = heights[l - 1];
                int nw = Math.max(1, pw / 2);
                int nh = Math.max(1, ph / 2);
                float[] prev = levels[l - 1];
                float[] next = new float[nw * nh];
                for (int y = 0; y < nh; y++) {
                    int y0 = Math.min(2 * y, ph - 1);
                    int y1 = Math.min(2 * y + 1, ph - 1);
                    for (int x = 0; x < nw; x++) {
                        int x0 = Math.min(2 * x, pw - 1);
                        int x1 = Math.min(2 * x + 1, pw - 1);
                        next[y * nw + x] = 0.25f * (prev[y0 * pw + x0] + prev[y0 * pw + x1] + prev[y1 * pw + x0] + prev[y1 * pw + x1]);
                    }
                }
                widths[l] = nw;
                heights[l] = nh;
                levels[l] = next;
            }
        }

        int width() {
            return widths[0];
        }

        int height() {
            return heights[0];
        }
    }

    /** Bilinear sample, clamped at the edges. */
    static float sample(float[] img, int w, int h, float x, float y) {
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (x > w - 1) x = w - 1;
        if (y > h - 1) y = h - 1;
        int x0 = (int) x;
        int y0 = (int) y;
        int x1 = Math.min(x0 + 1, w - 1);
        int y1 = Math.min(y0 + 1, h - 1);
        float fx = x - x0;
        float fy = y - y0;
        float a = img[y0 * w + x0];
        float b = img[y0 * w + x1];
        float c = img[y1 * w + x0];
        float d = img[y1 * w + x1];
        return (a + (b - a) * fx) * (1 - fy) + (c + (d - c) * fx) * fy;
    }

    /**
     * The smaller eigenvalue of the patch's gradient matrix, per pixel: how
     * much texture there is to follow, in both directions. Flat paint or a
     * single straight edge scores low.
     */
    static float minEigen(Pyramid pyramid, float x, float y, int radius) {
        float[] img = pyramid.levels[0];
        int w = pyramid.widths[0];
        int h = pyramid.heights[0];
        double gxx = 0;
        double gxy = 0;
        double gyy = 0;
        int n = 0;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                float px = x + dx;
                float py = y + dy;
                float ix = 0.5f * (sample(img, w, h, px + 1, py) - sample(img, w, h, px - 1, py));
                float iy = 0.5f * (sample(img, w, h, px, py + 1) - sample(img, w, h, px, py - 1));
                gxx += ix * ix;
                gxy += ix * iy;
                gyy += iy * iy;
                n++;
            }
        }
        gxx /= n;
        gxy /= n;
        gyy /= n;
        double trace = gxx + gyy;
        double det = gxx * gyy - gxy * gxy;
        double disc = Math.sqrt(Math.max(0, (trace * trace) / 4 - det));
        return (float) (trace / 2 - disc);
    }

    /**
     * Normalised cross-correlation of the patch around {@code (ax, ay)} in
     * {@code a} with the one around {@code (bx, by)} in {@code b}: 1 for the
     * same picture, 0 for unrelated ones.
     */
    static float ncc(Pyramid a, float ax, float ay, Pyramid b, float bx, float by, int radius) {
        int n = (2 * radius + 1) * (2 * radius + 1);
        float[] pa = new float[n];
        float[] pb = new float[n];
        double ma = 0;
        double mb = 0;
        int k = 0;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                pa[k] = sample(a.levels[0], a.widths[0], a.heights[0], ax + dx, ay + dy);
                pb[k] = sample(b.levels[0], b.widths[0], b.heights[0], bx + dx, by + dy);
                ma += pa[k];
                mb += pb[k];
                k++;
            }
        }
        ma /= n;
        mb /= n;
        double sab = 0;
        double saa = 0;
        double sbb = 0;
        for (int i = 0; i < n; i++) {
            double da = pa[i] - ma;
            double db = pb[i] - mb;
            sab += da * db;
            saa += da * da;
            sbb += db * db;
        }
        if (saa < 1e-6 || sbb < 1e-6) return 0;
        return (float) (sab / Math.sqrt(saa * sbb));
    }

    /**
     * Where each point of {@code from} went in {@code to}. {@code points} is
     * {@code [x0, y0, x1, y1, …]}; {@code out} gets the same layout, and
     * {@code ok[i]} says whether point {@code i} was found at all (a patch
     * with no texture, or one that left the frame, is not).
     */
    static void track(Pyramid from, Pyramid to, float[] points, float[] out, boolean[] ok, int radius) {
        int count = points.length / 2;
        int side = 2 * radius + 1;
        float[] patch = new float[side * side];
        float[] gx = new float[side * side];
        float[] gy = new float[side * side];
        for (int i = 0; i < count; i++) {
            float px = points[2 * i];
            float py = points[2 * i + 1];
            float guessX = 0;
            float guessY = 0;
            boolean found = true;
            for (int level = LEVELS - 1; level >= 0 && found; level--) {
                float scale = 1f / (1 << level);
                float[] a = from.levels[level];
                float[] b = to.levels[level];
                int w = from.widths[level];
                int h = from.heights[level];
                float lx = px * scale;
                float ly = py * scale;
                double gxx = 0;
                double gxy = 0;
                double gyy = 0;
                int k = 0;
                for (int dy = -radius; dy <= radius; dy++) {
                    for (int dx = -radius; dx <= radius; dx++) {
                        float sx = lx + dx;
                        float sy = ly + dy;
                        patch[k] = sample(a, w, h, sx, sy);
                        float ix = 0.5f * (sample(a, w, h, sx + 1, sy) - sample(a, w, h, sx - 1, sy));
                        float iy = 0.5f * (sample(a, w, h, sx, sy + 1) - sample(a, w, h, sx, sy - 1));
                        gx[k] = ix;
                        gy[k] = iy;
                        gxx += ix * ix;
                        gxy += ix * iy;
                        gyy += iy * iy;
                        k++;
                    }
                }
                double det = gxx * gyy - gxy * gxy;
                if (det < 1e-3 * side * side) {
                    // Nothing to lock on to at this level; finer levels may still have it.
                    if (level == 0) found = false;
                    if (level > 0) {
                        guessX *= 2;
                        guessY *= 2;
                    }
                    continue;
                }
                float vx = 0;
                float vy = 0;
                for (int iteration = 0; iteration < MAX_ITERATIONS; iteration++) {
                    float cx = lx + guessX + vx;
                    float cy = ly + guessY + vy;
                    if (cx < 0 || cy < 0 || cx > w - 1 || cy > h - 1) {
                        found = false;
                        break;
                    }
                    double bx = 0;
                    double by = 0;
                    k = 0;
                    for (int dy = -radius; dy <= radius; dy++) {
                        for (int dx = -radius; dx <= radius; dx++) {
                            float diff = patch[k] - sample(b, w, h, cx + dx, cy + dy);
                            bx += diff * gx[k];
                            by += diff * gy[k];
                            k++;
                        }
                    }
                    float stepX = (float) ((gyy * bx - gxy * by) / det);
                    float stepY = (float) ((gxx * by - gxy * bx) / det);
                    vx += stepX;
                    vy += stepY;
                    if (stepX * stepX + stepY * stepY < EPSILON * EPSILON) break;
                }
                if (!found) break;
                if (level > 0) {
                    guessX = 2 * (guessX + vx);
                    guessY = 2 * (guessY + vy);
                } else {
                    guessX += vx;
                    guessY += vy;
                }
            }
            float qx = px + guessX;
            float qy = py + guessY;
            int w0 = to.widths[0];
            int h0 = to.heights[0];
            ok[i] = found && qx >= 0 && qy >= 0 && qx <= w0 - 1 && qy <= h0 - 1 && !Float.isNaN(qx) && !Float.isNaN(qy);
            out[2 * i] = qx;
            out[2 * i + 1] = qy;
        }
    }
}
