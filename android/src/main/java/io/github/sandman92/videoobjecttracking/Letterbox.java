package io.github.sandman92.videoobjecttracking;

/**
 * A decoded frame as a model's input: upright, fitted from the input's top left, the rest grey
 * (114), as blue, green and red values of 0 to 255, as YOLOX was trained. Plain Java, for JUnit.
 * {@code docs/how-it-works.md} → "Detections".
 */
final class Letterbox {

    static final float PAD = 114;
    /** Samples taken per output pixel along each axis, at most: enough to average a 1080p frame down to 416. */
    static final int MAX_SAMPLES = 4;

    /** How a frame's YUV becomes RGB: its colour standard's luma weights and the range of its samples. */
    static final class Matrix {

        static final int BT601 = 601;
        static final int BT709 = 709;
        static final int BT2020 = 2020;

        final int standard;
        final boolean fullRange;
        final float yOffset;
        final float yScale;
        final float rCr;
        final float gCb;
        final float gCr;
        final float bCb;

        Matrix(int standard, boolean fullRange) {
            this.standard = standard;
            this.fullRange = fullRange;
            double kr = standard == BT709 ? 0.2126 : standard == BT2020 ? 0.2627 : 0.299;
            double kb = standard == BT709 ? 0.0722 : standard == BT2020 ? 0.0593 : 0.114;
            double kg = 1 - kr - kb;
            double c = fullRange ? 1 : 255.0 / 224;
            yOffset = fullRange ? 0 : 16;
            yScale = (float) (fullRange ? 1 : 255.0 / 219);
            rCr = (float) (2 * (1 - kr) * c);
            gCb = (float) (((2 * kb * (1 - kb)) / kg) * c);
            gCr = (float) (((2 * kr * (1 - kr)) / kg) * c);
            bCb = (float) (2 * (1 - kb) * c);
        }

        /**
         * The matrix for a frame of {@code width × height}, {@code standard} 0 and {@code fullRange}
         * null where the file does not say: BT.709 above 576 lines, else BT.601, limited range.
         */
        static Matrix of(int standard, Boolean fullRange, int width, int height) {
            int known = standard != 0 ? standard : Math.min(width, height) > 576 ? BT709 : BT601;
            return new Matrix(known, fullRange != null && fullRange);
        }
    }

    /** A YUV 4:2:0 frame as decoded: three planes, each with its strides, and the turn that shows it upright. */
    static final class Yuv {

        /** Coded size, before turning. */
        final int width;
        final int height;
        final byte[] y;
        final int yRow;
        final int yPixel;
        final byte[] u;
        final byte[] v;
        final int uvRow;
        final int uvPixel;
        /** 0 for 8-bit samples; 1 for 16-bit little-endian samples, whose high byte is read. */
        final int highByte;
        /** Clockwise, a multiple of 90. */
        final int rotation;
        final Matrix matrix;

        Yuv(
            int width,
            int height,
            byte[] y,
            int yRow,
            int yPixel,
            byte[] u,
            byte[] v,
            int uvRow,
            int uvPixel,
            int highByte,
            int rotation,
            Matrix matrix
        ) {
            this.width = width;
            this.height = height;
            this.y = y;
            this.yRow = yRow;
            this.yPixel = yPixel;
            this.u = u;
            this.v = v;
            this.uvRow = uvRow;
            this.uvPixel = uvPixel;
            this.highByte = highByte;
            this.rotation = rotation;
            this.matrix = matrix;
        }

        int shownWidth() {
            return rotation % 180 == 0 ? width : height;
        }

        int shownHeight() {
            return rotation % 180 == 0 ? height : width;
        }
    }

    private Letterbox() {}

    /** Fill {@code out}, {@code 3 × width × height} floats, from {@code frame}. */
    static void fill(Yuv frame, int width, int height, boolean channelsFirst, float[] out) {
        int shownW = frame.shownWidth();
        int shownH = frame.shownHeight();
        float scale = Math.min((float) width / shownW, (float) height / shownH);
        int fitW = Math.max(1, Math.min(width, Math.round(shownW * scale)));
        int fitH = Math.max(1, Math.min(height, Math.round(shownH * scale)));
        float stepX = (float) shownW / fitW;
        float stepY = (float) shownH / fitH;
        int nx = Math.max(1, Math.min(MAX_SAMPLES, (int) Math.ceil(stepX)));
        int ny = Math.max(1, Math.min(MAX_SAMPLES, (int) Math.ceil(stepY)));
        int plane = width * height;
        int[] coded = new int[2];
        Matrix m = frame.matrix;
        for (int oy = 0; oy < height; oy++) {
            for (int ox = 0; ox < width; ox++) {
                float b = PAD;
                float g = PAD;
                float r = PAD;
                if (ox < fitW && oy < fitH) {
                    int sy = 0;
                    int su = 0;
                    int sv = 0;
                    for (int j = 0; j < ny; j++) {
                        int shownY = Math.min(shownH - 1, (int) ((oy + (j + 0.5f) / ny) * stepY));
                        for (int i = 0; i < nx; i++) {
                            int shownX = Math.min(shownW - 1, (int) ((ox + (i + 0.5f) / nx) * stepX));
                            codedAt(frame, shownX, shownY, coded);
                            int x = coded[0];
                            int y = coded[1];
                            sy += frame.y[y * frame.yRow + x * frame.yPixel + frame.highByte] & 0xff;
                            int c = (y >> 1) * frame.uvRow + (x >> 1) * frame.uvPixel + frame.highByte;
                            su += frame.u[c] & 0xff;
                            sv += frame.v[c] & 0xff;
                        }
                    }
                    float n = nx * ny;
                    float luma = m.yScale * (sy / n - m.yOffset);
                    float cb = su / n - 128;
                    float cr = sv / n - 128;
                    r = clamp(luma + m.rCr * cr);
                    g = clamp(luma - m.gCb * cb - m.gCr * cr);
                    b = clamp(luma + m.bCb * cb);
                }
                int at = oy * width + ox;
                if (channelsFirst) {
                    out[at] = b;
                    out[plane + at] = g;
                    out[2 * plane + at] = r;
                } else {
                    out[3 * at] = b;
                    out[3 * at + 1] = g;
                    out[3 * at + 2] = r;
                }
            }
        }
    }

    /**
     * Fill {@code out}, {@code 3 × width × height} floats for the view's size, with a flat view
     * cut from an equirectangular frame. Each input pixel averages up to {@link #MAX_SAMPLES} ×
     * {@link #MAX_SAMPLES} samples spread over the part of the frame it covers.
     */
    static void fillView(Yuv frame, Sphere.View view, boolean channelsFirst, float[] out) {
        int width = view.width;
        int height = view.height;
        int shownW = frame.shownWidth();
        int shownH = frame.shownHeight();
        // Where each pixel's corners fall in the frame as shown, in pixels from its top-left edge.
        int columns = width + 1;
        double[] cu = new double[columns * (height + 1)];
        double[] cv = new double[cu.length];
        double cx = view.centreX();
        double cy = view.centreY();
        for (int j = 0; j <= height; j++) {
            double b = -(j - 0.5 - cy) / view.focal;
            for (int i = 0; i <= width; i++) {
                double a = (i - 0.5 - cx) / view.focal;
                double dx = view.forward[0] + a * view.right[0] + b * view.up[0];
                double dy = view.forward[1] + a * view.right[1] + b * view.up[1];
                double dz = view.forward[2] + a * view.right[2] + b * view.up[2];
                cu[j * columns + i] = ((Math.atan2(dx, dz) / Math.PI + 1) / 2) * shownW;
                cv[j * columns + i] = (0.5 - Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)) / Math.PI) * shownH;
            }
        }
        int plane = width * height;
        int[] coded = new int[2];
        Matrix m = frame.matrix;
        double half = shownW / 2.0;
        for (int oy = 0; oy < height; oy++) {
            for (int ox = 0; ox < width; ox++) {
                int k = oy * columns + ox;
                double u00 = cu[k];
                // The corners unwrapped next to the first, across the frame's left and right edges.
                double u10 = near(cu[k + 1], u00, half, shownW);
                double u01 = near(cu[k + columns], u00, half, shownW);
                double u11 = near(cu[k + columns + 1], u00, half, shownW);
                double v00 = cv[k];
                double v10 = cv[k + 1];
                double v01 = cv[k + columns];
                double v11 = cv[k + columns + 1];
                double spanU = Math.max(Math.max(u00, u10), Math.max(u01, u11)) - Math.min(Math.min(u00, u10), Math.min(u01, u11));
                double spanV = Math.max(Math.max(v00, v10), Math.max(v01, v11)) - Math.min(Math.min(v00, v10), Math.min(v01, v11));
                int n = Math.max(1, Math.min(MAX_SAMPLES, (int) Math.ceil(Math.max(spanU, spanV))));
                int sy = 0;
                int su = 0;
                int sv = 0;
                for (int q = 0; q < n; q++) {
                    double t = (q + 0.5) / n;
                    for (int p = 0; p < n; p++) {
                        double s = (p + 0.5) / n;
                        double u = (u00 * (1 - s) + u10 * s) * (1 - t) + (u01 * (1 - s) + u11 * s) * t;
                        double v = (v00 * (1 - s) + v10 * s) * (1 - t) + (v01 * (1 - s) + v11 * s) * t;
                        int x = Math.floorMod((int) Math.floor(u), shownW);
                        int y = Math.max(0, Math.min(shownH - 1, (int) Math.floor(v)));
                        codedAt(frame, x, y, coded);
                        sy += frame.y[coded[1] * frame.yRow + coded[0] * frame.yPixel + frame.highByte] & 0xff;
                        int c = (coded[1] >> 1) * frame.uvRow + (coded[0] >> 1) * frame.uvPixel + frame.highByte;
                        su += frame.u[c] & 0xff;
                        sv += frame.v[c] & 0xff;
                    }
                }
                float count = n * n;
                float luma = m.yScale * (sy / count - m.yOffset);
                float cb = su / count - 128;
                float cr = sv / count - 128;
                float r = clamp(luma + m.rCr * cr);
                float g = clamp(luma - m.gCb * cb - m.gCr * cr);
                float bl = clamp(luma + m.bCb * cb);
                int at = oy * width + ox;
                if (channelsFirst) {
                    out[at] = bl;
                    out[plane + at] = g;
                    out[2 * plane + at] = r;
                } else {
                    out[3 * at] = bl;
                    out[3 * at + 1] = g;
                    out[3 * at + 2] = r;
                }
            }
        }
    }

    /** {@code u} moved by a whole frame's width to within {@code half} of {@code to}. */
    private static double near(double u, double to, double half, int width) {
        if (u - to > half) return u - width;
        if (to - u > half) return u + width;
        return u;
    }

    /** The coded pixel shown at {@code (x, y)} of the upright frame. */
    static void codedAt(Yuv frame, int x, int y, int[] coded) {
        switch (frame.rotation) {
            case 90:
                coded[0] = y;
                coded[1] = frame.height - 1 - x;
                break;
            case 180:
                coded[0] = frame.width - 1 - x;
                coded[1] = frame.height - 1 - y;
                break;
            case 270:
                coded[0] = frame.width - 1 - y;
                coded[1] = x;
                break;
            default:
                coded[0] = x;
                coded[1] = y;
                break;
        }
    }

    private static float clamp(float value) {
        return value < 0 ? 0 : Math.min(255, value);
    }
}
