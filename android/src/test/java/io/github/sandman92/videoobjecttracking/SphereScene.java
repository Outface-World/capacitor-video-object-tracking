package io.github.sandman92.videoobjecttracking;

/**
 * A generated equirectangular scene for the unit tests: a textured card, as a camera at the
 * centre of the sphere sees it, moving along one of the paths of
 * {@code test-fixtures/sphere/scene.mjs} over a textured background that stands still. The
 * on-device tests and the iOS tests track the clips that script makes; this draws the same paths
 * without a decoder.
 */
final class SphereScene {

    /** The paths of {@code scene.mjs}: the card's centre and up vector at {@code t} from 0 to 1. */
    enum Path {
        EDGE,
        ABOVE,
        BELOW,
        OVERHEAD,
        UNDERFOOT,
        /** Along a great circle whose highest point is 80° up, the card upright: not in {@code scene.mjs}. */
        NEAR_POLE,
        /** Along the horizon from 110° to 230° of yaw, past {@link #COVER_YAW} and on across the edge: not in {@code scene.mjs}. */
        COVER;

        double[][] at(double t) {
            switch (this) {
                case EDGE:
                    return latitude(0, 150 + 60 * t);
                case ABOVE:
                    return latitude(60, 120 + 120 * t);
                case BELOW:
                    return latitude(-60, 120 + 120 * t);
                case COVER:
                    return latitude(0, 110 + 120 * t);
                case NEAR_POLE: {
                    double a = (-45 + 90 * t) * Sphere.RAD;
                    double[] peak = Sphere.direction(0, 80);
                    return new double[][] {
                        { Math.sin(a), Math.cos(a) * peak[1], Math.cos(a) * peak[2] },
                        { 0, 1, 0 }
                    };
                }
                case OVERHEAD: {
                    double a = (45 + 90 * t) * Sphere.RAD;
                    return new double[][] {
                        { 0, Math.sin(a), Math.cos(a) },
                        { 0, Math.cos(a), -Math.sin(a) }
                    };
                }
                default: {
                    double a = (45 + 90 * t) * Sphere.RAD;
                    return new double[][] {
                        { 0, -Math.sin(a), Math.cos(a) },
                        { 0, Math.cos(a), Math.sin(a) }
                    };
                }
            }
        }

        private static double[][] latitude(double pitch, double yaw) {
            return new double[][] { Sphere.direction(yaw, pitch), Sphere.direction(yaw, pitch + 90) };
        }
    }

    /** The card's height as an angle, and its width as a share of its height, as in {@code scene.mjs}. */
    static final double CARD_HEIGHT_DEG = 30;
    static final double CARD_ASPECT = 740.0 / 1220;
    static final double FPS = 30;
    /** The sides of the striped cover over {@link Path#COVER}, yaw in degrees, the frame's height. */
    static final double[] COVER_YAW = { 140, 172 };
    /** Where the dark patch of another look stands on {@link Path#COVER}, across the edge below the horizon. */
    static final double[] SECOND = { 180, -40 };
    static final double SECOND_RADIUS_DEG = 10;

    final int width;
    final int height;
    final int frames;
    final Path path;
    private final byte[] ground;
    private final float[] texture;
    private final int textureW;
    private final int textureH;
    private final double halfW;
    private final double halfH;

    SphereScene(Path path, int width, int height, int frames) {
        this.path = path;
        this.width = width;
        this.height = height;
        this.frames = frames;
        halfH = Math.tan((CARD_HEIGHT_DEG / 2) * Sphere.RAD);
        halfW = halfH * CARD_ASPECT;
        textureW = 120;
        textureH = (int) Math.round(textureW / CARD_ASPECT);
        texture = KnownMotion.texture(11, textureW, textureH, 6);
        ground = new byte[width * height];
        double[] second = Sphere.direction(SECOND[0], SECOND[1]);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double[] d = pixel(x + 0.5, y + 0.5);
                double value = background(d);
                if (path == Path.COVER && covered(x)) {
                    value = ((x + y) / 8) % 2 == 0 ? 150 : 110;
                } else if (path == Path.COVER && Sphere.angle(d, second) <= SECOND_RADIUS_DEG * Sphere.RAD) {
                    value = 4 + 36 * lattice(x, y, 7);
                }
                ground[y * width + x] = (byte) Math.round(value);
            }
        }
    }

    /** Whether the cover hides column {@code x} of a {@link Path#COVER} frame. */
    private boolean covered(int x) {
        double off = ((x + 0.5) / width) * 360 - 180 - COVER_YAW[0];
        off -= 360 * Math.floor(off / 360);
        return off <= COVER_YAW[1] - COVER_YAW[0];
    }

    /** How much of the card's width along the horizon the cover leaves in view on {@code frame}, 0 to 1. */
    double visible(int frame) {
        if (path != Path.COVER) return 1;
        double half = Math.atan(halfW) / Sphere.RAD;
        double off = Sphere.yaw(centre(frame)) - COVER_YAW[0];
        off -= 360 * Math.floor(off / 360 + 0.5);
        double hidden = Math.max(0, Math.min(off + half, COVER_YAW[1] - COVER_YAW[0]) - Math.max(off - half, 0));
        return 1 - hidden / (2 * half);
    }

    /** The dark patch's box, as fractions of the frame, running on past the right edge. */
    static double[] secondBox() {
        double halfYaw = Math.asin(Math.sin(SECOND_RADIUS_DEG * Sphere.RAD) / Math.cos(SECOND[1] * Sphere.RAD)) / Sphere.RAD;
        return new double[] {
            (SECOND[0] - halfYaw + 180) / 360,
            (90 - SECOND[1] - SECOND_RADIUS_DEG) / 180,
            (2 * halfYaw) / 360,
            (2 * SECOND_RADIUS_DEG) / 180
        };
    }

    long timeUs(int frame) {
        return Math.round((frame * 1e6) / FPS);
    }

    /** The card's centre on {@code frame}. */
    double[] centre(int frame) {
        return path.at(frame / (frames - 1.0))[0];
    }

    /** The card's true size: the angle across the smallest circle round its centre that holds it. */
    double sizeDeg() {
        return (2 * Math.atan(Math.hypot(halfW, halfH))) / Sphere.RAD;
    }

    /** The card's corners on {@code frame}. */
    double[][] corners(int frame) {
        double[][] k = frame(frame);
        double[][] out = new double[4][];
        int i = 0;
        for (int s = -1; s <= 1; s += 2) {
            for (int t = -1; t <= 1; t += 2) {
                out[i++] = Sphere.unit(new double[] {
                    k[0][0] + s * halfW * k[2][0] + t * halfH * k[1][0],
                    k[0][1] + s * halfW * k[2][1] + t * halfH * k[1][1],
                    k[0][2] + s * halfW * k[2][2] + t * halfH * k[1][2]
                });
            }
        }
        return out;
    }

    /**
     * A box drawn close round the card on {@code frame}, as fractions of the frame, the way
     * {@code scene.mjs} writes it: across the edges, or as wide as the frame over a pole.
     */
    double[] box(int frame) {
        double[][] k = frame(frame);
        int n = 64;
        double low = 90;
        double high = -90;
        double centreYaw = Sphere.yaw(k[0]);
        double left = Double.POSITIVE_INFINITY;
        double right = Double.NEGATIVE_INFINITY;
        for (int i = 0; i <= n; i++) {
            double a = -1 + (2.0 * i) / n;
            double[][] st = {
                { a, -1 },
                { a, 1 },
                { -1, a },
                { 1, a }
            };
            for (double[] p : st) {
                double[] d = Sphere.unit(new double[] {
                    k[0][0] + p[0] * halfW * k[2][0] + p[1] * halfH * k[1][0],
                    k[0][1] + p[0] * halfW * k[2][1] + p[1] * halfH * k[1][1],
                    k[0][2] + p[0] * halfW * k[2][2] + p[1] * halfH * k[1][2]
                });
                double pitch = Sphere.pitch(d);
                low = Math.min(low, pitch);
                high = Math.max(high, pitch);
                double off = Sphere.yaw(d) - centreYaw;
                off -= 360 * Math.rint(off / 360);
                left = Math.min(left, off);
                right = Math.max(right, off);
            }
        }
        for (int sign = 1; sign >= -1; sign -= 2) {
            double[] pole = { 0, sign, 0 };
            double along = Sphere.dot(pole, k[0]);
            if (along <= 0) continue;
            double s = Sphere.dot(pole, k[2]) / along / halfW;
            double t = Sphere.dot(pole, k[1]) / along / halfH;
            if (Math.abs(s) <= 1 && Math.abs(t) <= 1) {
                return sign > 0 ? new double[] { 0, 0, 1, (90 - low) / 180 } : new double[] { 0, (90 - high) / 180, 1, (90 + high) / 180 };
            }
        }
        double x = (centreYaw + left + 180) / 360;
        x -= Math.floor(x);
        return new double[] { x, (90 - high) / 180, (right - left) / 360, (high - low) / 180 };
    }

    /** The card's centre, up and right on {@code frame}. */
    private double[][] frame(int frame) {
        double[][] at = path.at(frame / (frames - 1.0));
        double[] c = Sphere.unit(at[0]);
        double along = Sphere.dot(at[1], c);
        double[] u = Sphere.unit(new double[] { at[1][0] - along * c[0], at[1][1] - along * c[1], at[1][2] - along * c[2] });
        return new double[][] { c, u, Sphere.cross(u, c) };
    }

    /** {@code frame}'s brightness, row-major, one byte a pixel. */
    LumaFrame luma(int frame) {
        byte[] out = ground.clone();
        double[][] k = frame(frame);
        double reach = Math.cos((sizeDeg() / 2 + 2) * Sphere.RAD);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (Sphere.dot(pixel(x + 0.5, y + 0.5), k[0]) < reach) continue;
                if (path == Path.COVER && covered(x)) continue;
                double sum = 0;
                for (int j = 0; j < 2; j++) {
                    for (int i = 0; i < 2; i++) {
                        double[] d = pixel(x + (i + 0.5) / 2, y + (j + 0.5) / 2);
                        double v = card(k, d);
                        sum += v < 0 ? background(d) : v;
                    }
                }
                out[y * width + x] = (byte) Math.round(sum / 4);
            }
        }
        return new LumaFrame(width, height, out, timeUs(frame));
    }

    private double[] pixel(double x, double y) {
        return Sphere.atFrame(x / width, y / height);
    }

    private double card(double[][] k, double[] d) {
        double along = Sphere.dot(d, k[0]);
        if (along <= 0) return -1;
        double s = Sphere.dot(d, k[2]) / along / halfW;
        double t = Sphere.dot(d, k[1]) / along / halfH;
        if (s < -1 || s > 1 || t < -1 || t > 1) return -1;
        double tx = Math.min(textureW - 1, Math.max(0, ((s + 1) / 2) * textureW - 0.5));
        double ty = Math.min(textureH - 1, Math.max(0, ((1 - t) / 2) * textureH - 0.5));
        return texture[(int) ty * textureW + (int) tx];
    }

    /** Smooth noise over the sphere, at a few degrees and at about one. */
    private static double background(double[] d) {
        double coarse = noise(d[0] * 22 + 31, d[1] * 22 + 57, d[2] * 22 + 11);
        double fine = noise(d[0] * 64 + 5, d[1] * 64 + 91, d[2] * 64 + 43);
        return Math.max(0, Math.min(255, 66 + 80 * (coarse - 0.5) + 50 * (fine - 0.5)));
    }

    private static double lattice(int i, int j, int k) {
        int h = (i * 374761393) ^ (j * 668265263) ^ (k * 1440662683);
        h = (h ^ (h >>> 13)) * 1274126177;
        return ((h ^ (h >>> 16)) & 0xffffffffL) / 4294967296.0;
    }

    private static double noise(double x, double y, double z) {
        int i = (int) Math.floor(x);
        int j = (int) Math.floor(y);
        int k = (int) Math.floor(z);
        double u = smooth(x - i);
        double v = smooth(y - j);
        double w = smooth(z - k);
        double p0 = lerp(lerp(lattice(i, j, k), lattice(i + 1, j, k), u), lerp(lattice(i, j + 1, k), lattice(i + 1, j + 1, k), u), v);
        double p1 = lerp(
            lerp(lattice(i, j, k + 1), lattice(i + 1, j, k + 1), u),
            lerp(lattice(i, j + 1, k + 1), lattice(i + 1, j + 1, k + 1), u),
            v
        );
        return lerp(p0, p1, w);
    }

    private static double smooth(double t) {
        return t * t * (3 - 2 * t);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    /** The frames as a {@link FrameReader}, as the device's decoder would hand them over. */
    FrameReader reader() {
        SphereScene scene = this;
        return new FrameReader() {
            @Override
            public long durationUs() {
                return scene.timeUs(frames - 1) + 1;
            }

            @Override
            public int width() {
                return width;
            }

            @Override
            public int height() {
                return height;
            }

            @Override
            public void decode(long fromUs, long toUs, long minGapUs, Sink sink) throws InterruptedException {
                long last = Long.MIN_VALUE;
                for (int f = 0; f < frames; f++) {
                    long t = scene.timeUs(f);
                    if (t < fromUs || t > toUs) continue;
                    if (last != Long.MIN_VALUE && t - last < minGapUs) continue;
                    last = t;
                    if (!sink.frame(scene.luma(f))) return;
                }
            }

            @Override
            public void close() {}
        };
    }
}
