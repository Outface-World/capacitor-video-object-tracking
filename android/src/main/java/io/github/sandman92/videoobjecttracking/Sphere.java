package io.github.sandman92.videoobjecttracking;

/**
 * Directions on the sphere of an equirectangular video, and flat views cut from it. Plain Java,
 * so it runs under JUnit. {@code Sphere.swift} is the same on iOS, and both run the cases in
 * {@code test-vectors/sphere.json}. {@code docs/how-it-works.md} → "360° video".
 *
 * <p>A direction is a unit vector: x to the right (yaw 90°), y up, z ahead (yaw 0°). The
 * equirectangular frame runs from yaw -180° at its left edge to 180° at its right, and from
 * pitch 90° at its top to -90° at its bottom.
 */
final class Sphere {

    static final double RAD = Math.PI / 180;
    /** Samples along each edge of a box when it is carried between the frame and a view. */
    static final int EDGE_SAMPLES = 32;

    private Sphere() {}

    static double[] direction(double yawDeg, double pitchDeg) {
        double y = yawDeg * RAD;
        double p = pitchDeg * RAD;
        return new double[] { Math.cos(p) * Math.sin(y), Math.sin(p), Math.cos(p) * Math.cos(y) };
    }

    /** Degrees, -180 to 180; 0 straight overhead and underfoot, where yaw has no meaning. */
    static double yaw(double[] d) {
        if (d[0] * d[0] + d[2] * d[2] < 1e-18) return 0;
        return Math.atan2(d[0], d[2]) / RAD;
    }

    /** Degrees, -90 to 90. */
    static double pitch(double[] d) {
        return Math.atan2(d[1], Math.sqrt(d[0] * d[0] + d[2] * d[2])) / RAD;
    }

    /** The direction at {@code (x, y)} of the frame, as fractions from its top left. */
    static double[] atFrame(double x, double y) {
        return direction(x * 360 - 180, 90 - y * 180);
    }

    static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    /** {@code a} scaled to length 1; null where it has no length. */
    static double[] unit(double[] a) {
        double n = Math.sqrt(dot(a, a));
        return n < 1e-12 ? null : new double[] { a[0] / n, a[1] / n, a[2] / n };
    }

    /** The angle between two directions, degrees. */
    static double angle(double[] a, double[] b) {
        return Math.atan2(Math.sqrt(dot(cross(a, b), cross(a, b))), dot(a, b)) / RAD;
    }

    /** {@code v} turned round the unit axis {@code k} by the angle whose cosine and sine are given. */
    private static double[] turn(double[] v, double[] k, double cos, double sin) {
        double[] kv = cross(k, v);
        double along = dot(k, v) * (1 - cos);
        return new double[] {
            v[0] * cos + kv[0] * sin + k[0] * along,
            v[1] * cos + kv[1] * sin + k[1] * along,
            v[2] * cos + kv[2] * sin + k[2] * along
        };
    }

    /**
     * A flat (perspective) view of the sphere, as a camera at its centre sees it: {@code width ×
     * height} pixels, its centre pointed along {@code forward}, its top along {@code up}.
     * Coordinates are pixel centres, as the tracker's are: the view's middle is at
     * {@code ((width - 1) / 2, (height - 1) / 2)}.
     */
    static final class View {

        final int width;
        final int height;
        /** Pixels from the middle to a point one unit off the view's axis, at distance 1. */
        final double focal;
        final double[] right;
        final double[] up;
        final double[] forward;

        View(int width, int height, double focal, double[] right, double[] up, double[] forward) {
            this.width = width;
            this.height = height;
            this.focal = focal;
            this.right = right;
            this.up = up;
            this.forward = forward;
        }

        /**
         * Pointed at {@code yaw}, {@code pitch}, upright: turned to the yaw first, then tilted to
         * the pitch. Straight overhead its top is towards yaw + 180°, straight underfoot towards
         * the yaw. {@code fovDeg} is the angle across its shorter side.
         */
        static View look(double yawDeg, double pitchDeg, int width, int height, double fovDeg) {
            double y = yawDeg * RAD;
            double p = pitchDeg * RAD;
            double[] forward = direction(yawDeg, pitchDeg);
            double[] right = { Math.cos(y), 0, -Math.sin(y) };
            double[] up = { -Math.sin(p) * Math.sin(y), Math.cos(p), -Math.sin(p) * Math.cos(y) };
            return new View(width, height, focalFor(width, height, fovDeg), right, up, forward);
        }

        /** Pointed at {@code d} by the view of {@link #look} at its yaw and pitch. */
        static View look(double[] d, int width, int height, double fovDeg) {
            return look(yaw(d), pitch(d), width, height, fovDeg);
        }

        static double focalFor(int width, int height, double fovDeg) {
            return Math.min(width, height) / 2.0 / Math.tan((fovDeg / 2) * RAD);
        }

        /** The same view pointed at {@code target} and upright, as {@link #look} points it. */
        View uprightAt(double[] target) {
            View upright = look(target, width, height, 90);
            return new View(width, height, focal, upright.right, upright.up, upright.forward);
        }

        /** The same view turned the shortest way to point at {@code target}: it keeps its roll along the way. */
        View turnedTo(double[] target) {
            double[] axis = cross(forward, target);
            double sin = Math.sqrt(dot(axis, axis));
            double cos = dot(forward, target);
            if (sin < 1e-12) {
                if (cos > 0) return this;
                // Straight behind: half a turn round the view's up.
                return new View(width, height, focal, neg(right), up, neg(forward));
            }
            double[] k = { axis[0] / sin, axis[1] / sin, axis[2] / sin };
            return new View(width, height, focal, turn(right, k, cos, sin), turn(up, k, cos, sin), unit(target));
        }

        private static double[] neg(double[] v) {
            return new double[] { -v[0], -v[1], -v[2] };
        }

        /** The direction through pixel {@code (x, y)}. */
        double[] ray(double x, double y) {
            double a = (x - (width - 1) / 2.0) / focal;
            double b = -(y - (height - 1) / 2.0) / focal;
            return unit(new double[] {
                forward[0] + a * right[0] + b * up[0],
                forward[1] + a * right[1] + b * up[1],
                forward[2] + a * right[2] + b * up[2]
            });
        }

        /** Where {@code d} falls in the view, into {@code out}; false for a direction at or behind its side. */
        boolean project(double[] d, double[] out) {
            double z = dot(d, forward);
            if (z <= 1e-6) return false;
            out[0] = (width - 1) / 2.0 + (focal * dot(d, right)) / z;
            out[1] = (height - 1) / 2.0 - (focal * dot(d, up)) / z;
            return true;
        }

        /** Its middle. */
        double centreX() {
            return (width - 1) / 2.0;
        }

        double centreY() {
            return (height - 1) / 2.0;
        }

        /**
         * The view drawn from the brightness of an equirectangular frame, bilinear, the frame
         * wrapping round from its right edge to its left.
         */
        LumaFrame render(LumaFrame frame) {
            byte[] out = new byte[width * height];
            int fw = frame.width;
            int fh = frame.height;
            byte[] src = frame.data;
            double cx = centreX();
            double cy = centreY();
            for (int y = 0; y < height; y++) {
                double b = -(y - cy) / focal;
                for (int x = 0; x < width; x++) {
                    double a = (x - cx) / focal;
                    double dx = forward[0] + a * right[0] + b * up[0];
                    double dy = forward[1] + a * right[1] + b * up[1];
                    double dz = forward[2] + a * right[2] + b * up[2];
                    double flat = Math.sqrt(dx * dx + dz * dz);
                    double u = ((Math.atan2(dx, dz) / Math.PI + 1) / 2) * fw - 0.5;
                    double v = (0.5 - Math.atan2(dy, flat) / Math.PI) * fh - 0.5;
                    out[y * width + x] = (byte) Math.round(bilinear(src, fw, fh, u, v));
                }
            }
            return new LumaFrame(width, height, out, frame.timeUs);
        }

        private static double bilinear(byte[] src, int w, int h, double u, double v) {
            double fu = Math.floor(u);
            int x0 = (int) fu;
            double tx = u - fu;
            v = Math.max(0, Math.min(h - 1, v));
            int y0 = Math.min(h - 2, (int) v);
            if (h == 1) y0 = 0;
            double ty = v - y0;
            int y1 = Math.min(h - 1, y0 + 1);
            int xa = Math.floorMod(x0, w);
            int xb = Math.floorMod(x0 + 1, w);
            double top = (src[y0 * w + xa] & 0xff) * (1 - tx) + (src[y0 * w + xb] & 0xff) * tx;
            double bottom = (src[y1 * w + xa] & 0xff) * (1 - tx) + (src[y1 * w + xb] & 0xff) * tx;
            return top * (1 - ty) + bottom * ty;
        }
    }

    /** The part of the sphere a box of the frame covers: its middle, its outline, its area and its size as an angle. */
    static final class Region {

        final double[] centre;
        /** Directions round its edge. */
        final double[][] outline;
        /** Directions spread evenly over it, and the share of its area each stands for. */
        final double[][] area;
        final double[] weight;
        /** Twice the widest angle from its middle to its edge, degrees. */
        final double sizeDeg;

        Region(double[] centre, double[][] outline, double[][] area, double[] weight) {
            this.centre = centre;
            this.outline = outline;
            this.area = area;
            this.weight = weight;
            double widest = 0;
            for (double[] d : outline) widest = Math.max(widest, angle(centre, d));
            this.sizeDeg = 2 * widest;
        }
    }

    /** Samples a side of a box's area is cut into. */
    static final int AREA_SAMPLES = 24;
    /** A box at least this wide, as a fraction of the frame, goes all the way round. */
    static final double WHOLE_WIDTH = 1 - 1e-6;

    /**
     * The part of the sphere covered by the box {@code (x, y, width, height)} of the frame, as
     * fractions; {@code x + width} may pass 1, across the right edge onto the left. Its middle is
     * the box's own middle, yaw and pitch halfway across: the mean of its area lies nearer the
     * horizon than the subject drawn round. A box as wide as the frame has no middle yaw: its
     * middle is the mean of its directions, each weighted by the area it stands for, which is the
     * point overhead or underfoot for a box that reaches the top or the bottom.
     */
    static Region region(double x, double y, double width, double height) {
        int n = AREA_SAMPLES;
        double[][] area = new double[n * n][];
        double[] weight = new double[n * n];
        double[] sum = new double[3];
        double total = 0;
        for (int j = 0; j < n; j++) {
            double fy = y + ((j + 0.5) * height) / n;
            double w = Math.cos((90 - fy * 180) * RAD);
            for (int i = 0; i < n; i++) {
                double[] d = atFrame(x + ((i + 0.5) * width) / n, fy);
                area[j * n + i] = d;
                weight[j * n + i] = w;
                total += w;
                sum[0] += w * d[0];
                sum[1] += w * d[1];
                sum[2] += w * d[2];
            }
        }
        for (int k = 0; k < weight.length; k++) weight[k] /= total;
        double[] centre = width < WHOLE_WIDTH ? null : unit(sum);
        // A band all the way round with no pole in it has no middle either: its centre line's middle stands in.
        if (centre == null || Math.sqrt(dot(sum, sum)) < 1e-3 * total) centre = atFrame(x + width / 2, y + height / 2);
        double[][] outline = new double[4 * (EDGE_SAMPLES + 1)][];
        int k = 0;
        for (int i = 0; i <= EDGE_SAMPLES; i++) {
            double t = (double) i / EDGE_SAMPLES;
            outline[k++] = atFrame(x + t * width, y);
            outline[k++] = atFrame(x + t * width, y + height);
            outline[k++] = atFrame(x, y + t * height);
            outline[k++] = atFrame(x + width, y + t * height);
        }
        return new Region(centre, outline, area, weight);
    }

    /** The part of the sphere round points of the frame: their middle, and the points as its outline. */
    static Region points(float[] xy) {
        double[][] outline = new double[xy.length / 2][];
        double[] weight = new double[outline.length];
        double[] sum = new double[3];
        for (int i = 0; i < outline.length; i++) {
            outline[i] = atFrame(xy[2 * i], xy[2 * i + 1]);
            weight[i] = 1.0 / outline.length;
            sum[0] += outline[i][0];
            sum[1] += outline[i][1];
            sum[2] += outline[i][2];
        }
        double[] centre = unit(sum);
        return new Region(centre != null ? centre : outline[0], outline, outline, weight);
    }

    /**
     * The box in {@code view} that stands for {@code region}, {@code [left, top, width, height]}
     * in pixel centres, held to the view: the box round the region's middle with the same spread
     * as the region's area seen in the view. A box of the frame near a pole covers far more than
     * the box round its subject; the box round its outline would be mostly background. Null
     * where the region reaches behind the view's side.
     */
    static float[] viewBox(View view, Region region) {
        double[] at = new double[2];
        for (double[] d : region.outline) if (!view.project(d, at)) return null;
        double mx = 0;
        double my = 0;
        double mxx = 0;
        double myy = 0;
        for (int i = 0; i < region.area.length; i++) {
            if (!view.project(region.area[i], at)) return null;
            double w = region.weight[i];
            mx += w * at[0];
            my += w * at[1];
            mxx += w * at[0] * at[0];
            myy += w * at[1] * at[1];
        }
        // A box of side 2a is uniform from -a to a: its spread is a / √3.
        double halfW = Math.sqrt(3 * Math.max(0, mxx - mx * mx));
        double halfH = Math.sqrt(3 * Math.max(0, myy - my * my));
        if (!view.project(region.centre, at)) return null;
        mx = at[0];
        my = at[1];
        double left = Math.max(-0.5, mx - halfW);
        double top = Math.max(-0.5, my - halfH);
        double right = Math.min(view.width - 0.5, mx + halfW);
        double bottom = Math.min(view.height - 0.5, my + halfH);
        return new float[] { (float) left, (float) top, (float) (right - left), (float) (bottom - top) };
    }

    /** Directions round the box of {@code view} with centre {@code (cx, cy)} and size {@code w × h}, pixels. */
    static double[][] outline(View view, double cx, double cy, double w, double h) {
        double[][] out = new double[4 * (EDGE_SAMPLES + 1)][];
        int k = 0;
        for (int i = 0; i <= EDGE_SAMPLES; i++) {
            double t = (double) i / EDGE_SAMPLES - 0.5;
            out[k++] = view.ray(cx + t * w, cy - h / 2);
            out[k++] = view.ray(cx + t * w, cy + h / 2);
            out[k++] = view.ray(cx - w / 2, cy + t * h);
            out[k++] = view.ray(cx + w / 2, cy + t * h);
        }
        return out;
    }

    /** Turns {@link #middle} takes. */
    static final int MIDDLE_TURNS = 4;

    /**
     * The middle of a box of a view, given its outline: the direction at the middle of the box
     * round the outline in a view pointed there, found by pointing a view at the middle and
     * again. Far from a view's axis the view stretches the far side of a subject, so the box's
     * own middle lies off the subject's; seen straight on it does not.
     */
    static double[] middle(double[][] outline, double[] start) {
        double[] centre = start;
        double[] at = new double[2];
        for (int turn = 0; turn < MIDDLE_TURNS; turn++) {
            View view = View.look(centre, 2, 2, 90);
            double left = Double.POSITIVE_INFINITY;
            double top = Double.POSITIVE_INFINITY;
            double right = Double.NEGATIVE_INFINITY;
            double bottom = Double.NEGATIVE_INFINITY;
            for (double[] d : outline) {
                if (!view.project(d, at)) return centre;
                left = Math.min(left, at[0]);
                right = Math.max(right, at[0]);
                top = Math.min(top, at[1]);
                bottom = Math.max(bottom, at[1]);
            }
            centre = view.ray((left + right) / 2, (top + bottom) / 2);
        }
        return centre;
    }

    /**
     * The box of the frame round the box of {@code view} with centre {@code (cx, cy)} and size
     * {@code w × h}: {@code [x, y, width, height]} as fractions, {@code x} from 0 to below 1 and
     * {@code x + width} past 1 where it lies across the edges. Where it covers the point straight
     * overhead or underfoot it is as wide as the frame and reaches the top or the bottom.
     */
    static double[] frameBox(View view, double cx, double cy, double w, double h) {
        double[][] outline = outline(view, cx, cy, w, h);
        double low = 90;
        double high = -90;
        for (double[] d : outline) {
            double p = pitch(d);
            low = Math.min(low, p);
            high = Math.max(high, p);
        }
        double[] at = new double[2];
        if (view.project(new double[] { 0, 1, 0 }, at) && inside(at, cx, cy, w, h)) {
            return new double[] { 0, 0, 1, (90 - low) / 180 };
        }
        if (view.project(new double[] { 0, -1, 0 }, at) && inside(at, cx, cy, w, h)) {
            double top = (90 - high) / 180;
            return new double[] { 0, top, 1, 1 - top };
        }
        double centreYaw = yaw(view.ray(cx, cy));
        double left = Double.POSITIVE_INFINITY;
        double right = Double.NEGATIVE_INFINITY;
        for (double[] d : outline) {
            double off = yaw(d) - centreYaw;
            off -= 360 * Math.rint(off / 360);
            left = Math.min(left, off);
            right = Math.max(right, off);
        }
        double x = (centreYaw + left + 180) / 360;
        x -= Math.floor(x);
        return new double[] { x, (90 - high) / 180, Math.min(1, (right - left) / 360), (high - low) / 180 };
    }

    private static boolean inside(double[] at, double cx, double cy, double w, double h) {
        return Math.abs(at[0] - cx) <= w / 2 && Math.abs(at[1] - cy) <= h / 2;
    }

    /**
     * The angle across the smallest circle round {@code centre} that holds every direction of
     * {@code around}, degrees. For a box, its corners are enough: the farthest point of a flat
     * box from a direction is one of its corners.
     */
    static double fieldOfView(double[] centre, double[][] around) {
        double widest = 0;
        for (double[] d : around) widest = Math.max(widest, angle(centre, d));
        return 2 * widest;
    }

    /** A box's field of view is this many times its corners' circle, so a centre a degree or two off still holds the subject. */
    static final double BOX_FOV_SPARE = 1.1;

    /** The field of view of the box of {@code view} with centre {@code (cx, cy)}, seen from {@code centre}, degrees. */
    static double boxFieldOfView(double[] centre, View view, double cx, double cy, double w, double h) {
        return Math.min(360, BOX_FOV_SPARE * fieldOfView(centre, corners(view, cx, cy, w, h)));
    }

    /** The four corners of the box of {@code view} with centre {@code (cx, cy)} and size {@code w × h}. */
    static double[][] corners(View view, double cx, double cy, double w, double h) {
        return new double[][] {
            view.ray(cx - w / 2, cy - h / 2),
            view.ray(cx + w / 2, cy - h / 2),
            view.ray(cx - w / 2, cy + h / 2),
            view.ray(cx + w / 2, cy + h / 2)
        };
    }
}
