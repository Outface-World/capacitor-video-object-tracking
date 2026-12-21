package io.github.sandman92.videoobjecttracking;

/**
 * What a subject looks like, for finding it again: the colours inside its box, weighted towards
 * the middle, in the top half and the bottom half of the box. {@code Appearance.swift} is the
 * same on iOS. Plain Java, so it runs under JUnit. {@code docs/how-it-works.md} → "Finding a
 * subject again".
 */
final class Appearance {

    /** Brightness levels, and levels of each colour difference, in a histogram. */
    static final int Y_BINS = 8;
    static final int C_BINS = 4;
    static final int BINS = Y_BINS * C_BINS * C_BINS;

    private Appearance() {}

    /**
     * The look of what is inside {@code box} ({@code [x, y, width, height]}, fractions of the
     * frame): one histogram for each half, {@link #BINS} values each, each half summing to 1, or
     * to 0 where the half holds no sample.
     */
    static float[] of(LumaFrame frame, float[] box) {
        return of(frame, box, false);
    }

    /**
     * The same, on an equirectangular frame for {@code wraps}: a box that runs on past the right edge
     * takes the rest of its samples from the left.
     */
    static float[] of(LumaFrame frame, float[] box, boolean wraps) {
        float[] look = new float[2 * BINS];
        int w = frame.width;
        int h = frame.height;
        int cw = LumaFrame.chromaWidth(w);
        int ch = LumaFrame.chromaHeight(h);
        boolean full = frame.matrix == null || frame.matrix.fullRange;
        float cx = box[0] + box[2] / 2;
        float cy = box[1] + box[3] / 2;
        float rx = box[2] / 2;
        float ry = box[3] / 2;
        if (!(rx > 0) || !(ry > 0)) return look;
        int k0 = Math.max(0, (int) Math.floor((box[0] * w) / 2));
        int k1 = (int) Math.ceil(((box[0] + box[2]) * w) / 2);
        k1 = wraps ? Math.min(k0 + cw - 1, k1) : Math.min(cw - 1, k1);
        int j0 = Math.max(0, (int) Math.floor((box[1] * h) / 2));
        int j1 = Math.min(ch - 1, (int) Math.ceil(((box[1] + box[3]) * h) / 2));
        for (int j = j0; j <= j1; j++) {
            float ny = ((2f * j + 1) / h - cy) / ry;
            if (ny <= -1 || ny >= 1) continue;
            int half = ny < 0 ? 0 : BINS;
            int y0 = Math.min(2 * j, h - 1);
            int y1 = Math.min(2 * j + 1, h - 1);
            for (int k = k0; k <= k1; k++) {
                float nx = ((2f * k + 1) / w - cx) / rx;
                float r2 = nx * nx + ny * ny;
                if (r2 >= 1) continue;
                int kk = k % cw;
                int x0 = Math.min(2 * kk, w - 1);
                int x1 = Math.min(2 * kk + 1, w - 1);
                int luma =
                    ((frame.data[y0 * w + x0] & 0xff) +
                        (frame.data[y0 * w + x1] & 0xff) +
                        (frame.data[y1 * w + x0] & 0xff) +
                        (frame.data[y1 * w + x1] & 0xff) +
                        2) /
                    4;
                int u = frame.u == null ? 128 : frame.u[j * cw + kk] & 0xff;
                int v = frame.v == null ? 128 : frame.v[j * cw + kk] & 0xff;
                if (!full) {
                    luma = fullLuma(luma);
                    u = fullChroma(u);
                    v = fullChroma(v);
                }
                int bin = ((luma * Y_BINS) >> 8) * C_BINS * C_BINS + ((u * C_BINS) >> 8) * C_BINS + ((v * C_BINS) >> 8);
                look[half + bin] += 1 - r2;
            }
        }
        normalise(look, 0);
        normalise(look, BINS);
        return look;
    }

    /** A limited-range brightness (16 to 235) as full range. */
    static int fullLuma(int value) {
        return clamp(Math.round(((value - 16) * 255f) / 219));
    }

    /** A limited-range colour difference (16 to 240) as full range. */
    static int fullChroma(int value) {
        return clamp(Math.round(((value - 128) * 255f) / 224 + 128));
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : Math.min(255, value);
    }

    private static void normalise(float[] look, int from) {
        float sum = 0;
        for (int i = from; i < from + BINS; i++) sum += look[i];
        if (sum <= 0) return;
        for (int i = from; i < from + BINS; i++) look[i] /= sum;
    }

    /**
     * How alike two looks are, 0 to 1: the Bhattacharyya coefficient of each half's histograms,
     * averaged over the two halves. A half empty in either look counts 0.
     */
    static float likeness(float[] a, float[] b) {
        float total = 0;
        for (int half = 0; half < 2; half++) {
            float sum = 0;
            for (int i = half * BINS; i < (half + 1) * BINS; i++) sum += (float) Math.sqrt(a[i] * b[i]);
            total += Math.min(1f, sum);
        }
        return total / 2;
    }

    /** The subject's look: a running mean of the looks the detector confirmed while it was tracked. */
    static final class Template {

        /** The weight of the newest look, at least: an old look fades over about ten. */
        static final float MIN_WEIGHT = 0.1f;

        private float[] mean;
        private int count;

        void add(float[] look) {
            count++;
            if (mean == null) {
                mean = look.clone();
                return;
            }
            float weight = Math.max(1f / count, MIN_WEIGHT);
            for (int i = 0; i < mean.length; i++) mean[i] += weight * (look[i] - mean[i]);
        }

        /** The likeness of {@code look} to the subject; 0 before any look is added. */
        float score(float[] look) {
            return mean == null ? 0 : likeness(mean, look);
        }
    }
}
