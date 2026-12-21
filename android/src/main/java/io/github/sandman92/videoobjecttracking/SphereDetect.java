package io.github.sandman92.videoobjecttracking;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code detect()} on an equirectangular frame: the model runs on flat views that together cover
 * the sphere, and a subject seen in more than one is returned once. {@code SphereDetect.swift} is
 * the same on iOS. {@code docs/how-it-works.md} → "360° video".
 */
final class SphereDetect {

    /** Each view's angle across the model input's shorter side, degrees. */
    static final double VIEW_DEG = 110;
    /** The narrowest view round a followed subject, degrees: a smaller subject is not enlarged further. */
    static final double NEAR_MIN_DEG = 40;
    /**
     * Each view's yaw and pitch: six round the horizon, and four each at 60° above and below,
     * which see a subject standing upright there upright, and see the points overhead and
     * underfoot 30° from their middle.
     */
    static final double[][] VIEWS = {
        { 0, 0 },
        { 60, 0 },
        { 120, 0 },
        { 180, 0 },
        { -120, 0 },
        { -60, 0 },
        { 0, 60 },
        { 90, 60 },
        { 180, 60 },
        { -90, 60 },
        { 0, -60 },
        { 90, -60 },
        { 180, -60 },
        { -90, -60 }
    };
    /** A box nearer a view's edge than this, input pixels, is cut by it: another view may hold all of it. */
    static final double EDGE_PX = 2;
    /**
     * Within one view the decoder has already decided: two boxes are one subject past
     * {@link YoloxDecoder#ANY_LABEL_IOU}, or past this with one label.
     */
    static final double SAME_LABEL_IOU = YoloxDecoder.SAME_LABEL_IOU;
    static final double ANY_LABEL_IOU = YoloxDecoder.ANY_LABEL_IOU;
    /**
     * Two boxes of one label from two views are one subject when this much of the smaller lies in
     * the larger: a view sees a subject far from its middle turned and stretched, so its box grows.
     */
    static final double SAME_LABEL_INSIDE = 0.7;
    /**
     * Or this much, where a view's edge cuts one of them: the box round a piece near a view's edge,
     * where the view stretches most, holds background the subject's box does not.
     */
    static final double CUT_INSIDE = 0.4;
    /**
     * Two boxes of different labels are one subject by {@link #SAME_LABEL_INSIDE} or {@link #CUT_INSIDE}
     * only if the smaller is more than this share of the larger: a far smaller one is a subject inside the other.
     */
    static final double PIECE_SIZE = 0.1;
    /** {@link #cannotJoin} uses the region an outline can reach only for outlines within the angle of this cosine (80°) of the middle of the view between them. */
    static final double BOUND_COS = Math.cos(80 * Sphere.RAD);

    /** One subject on the sphere. */
    static final class Found {

        final String label;
        final float confidence;
        /** Which of the views it was seen in. */
        final int view;
        /** Whether the view it was seen in holds all of it. */
        final boolean whole;
        /** How far its centre is from the middle of the view it was seen in, degrees. */
        final double offAxis;
        final double[] centre;
        /** Directions round its box. */
        final double[][] outline;
        /** {@code [x, y, width, height]} as fractions of the frame, {@link Sphere#frameBox}'s. */
        final double[] box;
        final double fieldOfView;

        Found(
            String label,
            float confidence,
            int view,
            boolean whole,
            double offAxis,
            double[] centre,
            double[][] outline,
            double[] box,
            double fieldOfView
        ) {
            this.label = label;
            this.confidence = confidence;
            this.view = view;
            this.whole = whole;
            this.offAxis = offAxis;
            this.centre = centre;
            this.outline = outline;
            this.box = box;
            this.fieldOfView = fieldOfView;
        }

        /** The same, named {@code label} with {@code confidence}. */
        Found named(String label, float confidence) {
            return new Found(label, confidence, view, whole, offAxis, centre, outline, box, fieldOfView);
        }

        /**
         * The API's {@code Detection} for an equirectangular frame: positions to a 100,000th of the
         * frame, the far edges rounded and the sizes taken from them, as for a flat frame;
         * directions and angles to a 1,000th of a degree.
         */
        JSONObject json() throws JSONException {
            long left = units(box[0]);
            long right = units(box[0] + box[2]);
            if (left >= 100_000) {
                left -= 100_000;
                right -= 100_000;
            }
            long top = units(box[1]);
            long bottom = units(box[1] + box[3]);
            return new JSONObject()
                .put("label", label)
                .put("confidence", Math.round(confidence * 1e3) / 1e3)
                .put(
                    "box",
                    new JSONObject()
                        .put("x", left / 1e5)
                        .put("y", top / 1e5)
                        .put("width", (right - left) / 1e5)
                        .put("height", (bottom - top) / 1e5)
                )
                .put("yaw", degrees(Sphere.yaw(centre)))
                .put("pitch", degrees(Sphere.pitch(centre)))
                .put("fieldOfView", degrees(fieldOfView));
        }

        private static long units(double value) {
            return Math.round(value * 1e5);
        }

        private static double degrees(double value) {
            return Math.round(value * 1e3) / 1e3;
        }
    }

    /** What the model ran on: fills its input from a view, runs it, and decodes its output. */
    interface Model {
        List<YoloxDecoder.Detection> run(Sphere.View view) throws Exception;
    }

    private SphereDetect() {}

    /** The views a model of input {@code width × height} runs on. */
    static List<Sphere.View> views(int width, int height) {
        List<Sphere.View> views = new ArrayList<>(VIEWS.length);
        for (double[] at : VIEWS) views.add(Sphere.View.look(at[0], at[1], width, height, VIEW_DEG));
        return views;
    }

    /**
     * The view round a followed subject in {@code box} of the frame ({@code x + width} perhaps past
     * 1): pointed at its middle and twice its size, from {@link #NEAR_MIN_DEG} to {@link #VIEW_DEG}.
     * A subject in the middle of a view of {@link #VIEW_DEG} is drawn at its smallest.
     */
    static Sphere.View near(float[] box, int width, int height) {
        Sphere.Region region = Sphere.region(box[0], box[1], box[2], box[3]);
        double fov = Math.min(VIEW_DEG, Math.max(NEAR_MIN_DEG, 2 * region.sizeDeg));
        return Sphere.View.look(region.centre, width, height, fov);
    }

    /**
     * Every subject on the sphere: the model's detections in each view, each subject once, the
     * most confident first and at most {@code maxResults}. {@code model} keeps only the labels
     * and confidence asked for.
     */
    static List<Found> detect(List<Sphere.View> views, Model model, int maxResults) throws Exception {
        // merge keeps each group's views in the bits of a long.
        if (views.size() > Long.SIZE) throw new IllegalArgumentException("more than " + Long.SIZE + " views");
        List<Found> all = new ArrayList<>();
        for (int v = 0; v < views.size(); v++) {
            for (YoloxDecoder.Detection d : model.run(views.get(v))) all.add(found(views.get(v), v, d));
        }
        return merge(all, maxResults);
    }

    /** A detection in {@code view}, the {@code index}th, its box in fractions of the view, on the sphere. */
    static Found found(Sphere.View view, int index, YoloxDecoder.Detection d) {
        double x0 = d.x * view.width;
        double y0 = d.y * view.height;
        double w = d.width * view.width;
        double h = d.height * view.height;
        // Pixel centres sit half a pixel in from the edges the model's boxes count from.
        double cx = x0 + w / 2 - 0.5;
        double cy = y0 + h / 2 - 0.5;
        boolean whole = x0 > EDGE_PX && y0 > EDGE_PX && x0 + w < view.width - EDGE_PX && y0 + h < view.height - EDGE_PX;
        double[][] outline = Sphere.outline(view, cx, cy, w, h);
        double[] centre = Sphere.middle(outline, view.ray(cx, cy));
        return new Found(
            d.label,
            d.confidence,
            index,
            whole,
            Sphere.angle(centre, view.forward),
            centre,
            outline,
            Sphere.frameBox(view, cx, cy, w, h),
            Sphere.boxFieldOfView(centre, view, cx, cy, w, h)
        );
    }

    /**
     * Each subject once: boxes of one label grouped, then groups joined where no view holds both. A
     * group stands as its first, with its most confident's label and confidence. How-it-works → "Merging".
     */
    static List<Found> merge(List<Found> all, int maxResults) {
        List<Found> order = new ArrayList<>(all);
        order.sort((a, b) -> a.whole != b.whole ? (a.whole ? -1 : 1) : Double.compare(a.offAxis, b.offAxis));
        List<List<Edge>> edges = edges(order);
        int n = order.size();
        int[] groupOf = new int[n];
        long[] views = new long[n];
        List<List<Integer>> groups = new ArrayList<>();
        // The first stage: each detection, in order, joins the group it overlaps best of its own label, the earliest on a tie.
        for (int i = 0; i < n; i++) {
            long seen = 1L << order.get(i).view;
            int into = -1;
            double bestIou = -1;
            for (Edge e : edges.get(i)) {
                int g = groupOf[e.other];
                if (!e.pair.oneLabel || (views[g] & seen) != 0) continue;
                if (e.pair.iou > bestIou || (e.pair.iou == bestIou && g < into)) {
                    bestIou = e.pair.iou;
                    into = g;
                }
            }
            if (into < 0) {
                into = groups.size();
                groups.add(new ArrayList<>());
            }
            groups.get(into).add(i);
            views[into] |= seen;
            groupOf[i] = into;
        }
        boolean[] left = joinGroups(groups, views, groupOf, edges);
        List<Found> out = new ArrayList<>(groups.size());
        for (int g = 0; g < groups.size(); g++) {
            if (!left[g]) continue;
            List<Integer> members = groups.get(g);
            int first = members.get(0);
            int best = first;
            for (int i : members) {
                first = Math.min(first, i);
                if (order.get(i).confidence > order.get(best).confidence) best = i;
            }
            out.add(order.get(first).named(order.get(best).label, order.get(best).confidence));
        }
        out.sort((a, b) -> Float.compare(b.confidence, a.confidence));
        return out.size() > maxResults ? new ArrayList<>(out.subList(0, maxResults)) : out;
    }

    /** An earlier detection, by its place in the order, from another view, and how the two compare. */
    private static final class Edge {

        final int other;
        final Pair pair;

        Edge(int other, Pair pair) {
            this.other = other;
            this.pair = pair;
        }
    }

    /** For each of {@code order}, the earlier ones from other views that it may be one subject with. */
    private static List<List<Edge>> edges(List<Found> order) {
        int n = order.size();
        Reach[] reach = new Reach[n];
        for (int i = 0; i < n; i++) reach[i] = reach(order.get(i));
        List<List<Edge>> edges = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Found a = order.get(i);
            List<Edge> earlier = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                Found b = order.get(j);
                if (a.view == b.view || cannotJoin(a, reach[i], b, reach[j])) continue;
                Pair p = pair(a, b);
                if (p.oneLabel || p.anyLabel) earlier.add(new Edge(j, p));
            }
            edges.add(earlier);
        }
        return edges;
    }

    /** Two groups that may join, and the best IoU of a pair between them. */
    private static final class Join implements Comparable<Join> {

        final double iou;
        final int a;
        final int b;

        Join(double iou, int a, int b) {
            this.iou = iou;
            this.a = a;
            this.b = b;
        }

        /** The best IoU first, then the earliest groups, as a scan of every two groups in order picks. */
        @Override
        public int compareTo(Join o) {
            if (iou != o.iou) return Double.compare(o.iou, iou);
            return a != o.a ? Integer.compare(a, o.a) : Integer.compare(b, o.b);
        }
    }

    /**
     * The second stage: two groups join, the best pair first, while any pair can; the earlier group
     * takes the later's members after its own. Returns which groups are left.
     */
    private static boolean[] joinGroups(List<List<Integer>> groups, long[] views, int[] groupOf, List<List<Edge>> edges) {
        int count = groups.size();
        List<Map<Integer, Double>> best = new ArrayList<>(count);
        for (int g = 0; g < count; g++) best.add(new HashMap<>());
        for (int i = 0; i < edges.size(); i++) {
            for (Edge e : edges.get(i)) {
                int g = groupOf[i];
                int h = groupOf[e.other];
                if (!e.pair.anyLabel || g == h) continue;
                best.get(g).merge(h, e.pair.iou, Math::max);
                best.get(h).merge(g, e.pair.iou, Math::max);
            }
        }
        PriorityQueue<Join> joins = new PriorityQueue<>();
        for (int g = 0; g < count; g++) {
            for (Map.Entry<Integer, Double> e : best.get(g).entrySet()) {
                if (g < e.getKey()) joins.add(new Join(e.getValue(), g, e.getKey()));
            }
        }
        boolean[] left = new boolean[count];
        Arrays.fill(left, true);
        while (!joins.isEmpty()) {
            Join j = joins.poll();
            if (!left[j.a] || !left[j.b] || (views[j.a] & views[j.b]) != 0) continue;
            // A join whose groups have since joined others has a newer entry.
            Double now = best.get(j.a).get(j.b);
            if (now == null || now.doubleValue() != j.iou) continue;
            groups.get(j.a).addAll(groups.get(j.b));
            views[j.a] |= views[j.b];
            left[j.b] = false;
            Map<Integer, Double> into = best.get(j.a);
            into.remove(j.b);
            for (Map.Entry<Integer, Double> e : best.get(j.b).entrySet()) {
                int c = e.getKey();
                if (c == j.a) continue;
                best.get(c).remove(j.b);
                double iou = Math.max(into.getOrDefault(c, -1.0), e.getValue());
                into.put(c, iou);
                best.get(c).put(j.a, iou);
                joins.add(new Join(iou, Math.min(j.a, c), Math.max(j.a, c)));
            }
            best.set(j.b, new HashMap<>());
        }
        return left;
    }

    /** Two detections from two views, their boxes compared in a view pointed between them. */
    static final class Pair {

        final double iou;
        /** Whether they are one subject in the first stage: of one label, past {@link #SAME_LABEL_IOU} or one inside the other. */
        final boolean oneLabel;
        /** Whether they are one subject in the second stage, whatever their labels: past {@link #SAME_LABEL_IOU}, or one inside the other and alike in size. */
        final boolean anyLabel;

        Pair(double iou, boolean oneLabel, boolean anyLabel) {
            this.iou = iou;
            this.oneLabel = oneLabel;
            this.anyLabel = anyLabel;
        }
    }

    /** {@code a} and {@code b}, seen by two views, compared. */
    static Pair pair(Found a, Found b) {
        double[] o = overlap(a, b);
        if (o == null) return new Pair(0, false, false);
        double iou = o[0] / (o[1] + o[2] - o[0]);
        boolean sameLabel = a.label.equals(b.label);
        boolean whole = a.whole && b.whole;
        double smaller = Math.min(o[1], o[2]);
        boolean inside = o[0] > (whole ? SAME_LABEL_INSIDE : CUT_INSIDE) * smaller;
        boolean alike = inside && smaller > PIECE_SIZE * Math.max(o[1], o[2]);
        boolean joined = iou > SAME_LABEL_IOU || alike;
        return new Pair(iou, sameLabel && (joined || inside), joined);
    }

    /** The largest angle from a detection's centre to its outline, by its cosine, sine and tangent. */
    static final class Reach {

        final double cos;
        final double sin;
        final double tan;

        Reach(double radians) {
            cos = Math.cos(radians);
            sin = Math.sin(radians);
            tan = Math.tan(radians);
        }
    }

    static Reach reach(Found f) {
        double reach = 0;
        for (double[] d : f.outline) reach = Math.max(reach, Sphere.angle(f.centre, d) * Sphere.RAD);
        return new Reach(reach);
    }

    /**
     * Whether {@link #pair} finds {@code a} and {@code b} one subject in neither stage, from their
     * centres, {@code reachA} and {@code reachB}, the angles their outlines lie within, and their
     * corners. How-it-works → "Merging" has the bounds.
     */
    static boolean cannotJoin(Found a, Reach reachA, Found b, Reach reachB) {
        double cos = Sphere.dot(a.centre, b.centre);
        if (cos <= 0) return true;
        // Half the angle between the centres, by its cosine, sine and tangent.
        double cosHalf = Math.sqrt((1 + cos) / 2);
        double sinHalf = Math.sqrt(Math.max(0, (1 - cos) / 2));
        double farCosA = cosHalf * reachA.cos - sinHalf * reachA.sin;
        double farCosB = cosHalf * reachB.cos - sinHalf * reachB.sin;
        if (farCosA > BOUND_COS && farCosB > BOUND_COS) {
            double tanHalf = sinHalf / cosHalf;
            double[] ra = region(tanHalf, reachA, farCosA);
            double[] rb = region(tanHalf, reachB, farCosB);
            // Each region's box lies within its half-diagonal of its middle, across and down.
            double apart = (ra[0] + ra[1]) / 2 + (rb[0] + rb[1]) / 2;
            double reach = halfDiagonal(ra) + halfDiagonal(rb);
            if (apart >= Math.sqrt(2) * reach) return true;
        }
        double[] between = Sphere.unit(new double[] { a.centre[0] + b.centre[0], a.centre[1] + b.centre[1], a.centre[2] + b.centre[2] });
        Sphere.View view = Sphere.View.look(between, 2, 2, 90);
        double[] p = cornerBox(view, a.outline);
        double[] q = cornerBox(view, b.outline);
        // A corner behind the view is a point of the outline that overlap finds behind it too.
        if (p == null || q == null) return true;
        // overlap's boxes hold these, and pass them by rounding at most.
        double spare = 1e-9 * (1 + Math.max(Math.max(p[2] - p[0], p[3] - p[1]), Math.max(q[2] - q[0], q[3] - q[1])));
        double w = Math.min(p[2], q[2]) - Math.max(p[0], q[0]) + 2 * spare;
        double h = Math.min(p[3], q[3]) - Math.max(p[1], q[1]) + 2 * spare;
        if (w <= 0 || h <= 0) return true;
        double both = w * h;
        double areaA = (p[2] - p[0]) * (p[3] - p[1]);
        double areaB = (q[2] - q[0]) * (q[3] - q[1]);
        double union = Math.max(areaA + areaB - both, Math.max(areaA, areaB));
        if (union <= 0) return false;
        if (both / union > SAME_LABEL_IOU) return false;
        boolean inside = both > (a.whole && b.whole ? SAME_LABEL_INSIDE : CUT_INSIDE) * Math.min(areaA, areaB);
        if (a.label.equals(b.label)) return !inside;
        double mostA = (p[2] - p[0] + 2 * spare) * (p[3] - p[1] + 2 * spare);
        double mostB = (q[2] - q[0] + 2 * spare) * (q[3] - q[1] + 2 * spare);
        return !(inside && Math.min(mostA, mostB) > PIECE_SIZE * Math.max(areaA, areaB));
    }

    /**
     * {@code [near, far, across]}: a box {@code atan(tanHalf)} from the view's middle, its outline
     * within {@code reach}, lies from near to far along its centre's line and within across of it.
     * {@code farCos} is the cosine of the two angles' sum.
     */
    private static double[] region(double tanHalf, Reach reach, double farCos) {
        double near = (tanHalf - reach.tan) / (1 + tanHalf * reach.tan);
        double far = (tanHalf + reach.tan) / (1 - tanHalf * reach.tan);
        double spare = 1e-9 * (1 + Math.abs(far));
        return new double[] { near - spare, far + spare, reach.sin / farCos + spare };
    }

    private static double halfDiagonal(double[] region) {
        double along = (region[1] - region[0]) / 2;
        return Math.sqrt(along * along + region[2] * region[2]);
    }

    /** {@code [left, top, right, bottom]} round the corners of {@code outline} in {@code view}; null where one is behind it. */
    private static double[] cornerBox(Sphere.View view, double[][] outline) {
        double[] b = { Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY };
        double[] at = new double[2];
        for (int k : Sphere.OUTLINE_CORNERS) {
            if (!view.project(outline[k], at)) return null;
            b[0] = Math.min(b[0], at[0]);
            b[1] = Math.min(b[1], at[1]);
            b[2] = Math.max(b[2], at[0]);
            b[3] = Math.max(b[3], at[1]);
        }
        return b;
    }

    /**
     * {@code [overlap, area of a, area of b]} of their boxes in a view pointed between them; null
     * where they do not overlap.
     */
    private static double[] overlap(Found a, Found b) {
        if (Sphere.dot(a.centre, b.centre) <= 0) return null;
        double[] between = Sphere.unit(new double[] { a.centre[0] + b.centre[0], a.centre[1] + b.centre[1], a.centre[2] + b.centre[2] });
        Sphere.View view = Sphere.View.look(between, 2, 2, 90);
        double[] p = bounds(view, a.outline);
        double[] q = bounds(view, b.outline);
        if (p == null || q == null) return null;
        double w = Math.min(p[2], q[2]) - Math.max(p[0], q[0]);
        double h = Math.min(p[3], q[3]) - Math.max(p[1], q[1]);
        if (w <= 0 || h <= 0) return null;
        return new double[] { w * h, (p[2] - p[0]) * (p[3] - p[1]), (q[2] - q[0]) * (q[3] - q[1]) };
    }

    /** {@code [left, top, right, bottom]} round {@code outline} in {@code view}; null where part is behind it. */
    private static double[] bounds(Sphere.View view, double[][] outline) {
        double[] b = { Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY };
        double[] at = new double[2];
        for (double[] d : outline) {
            if (!view.project(d, at)) return null;
            b[0] = Math.min(b[0], at[0]);
            b[1] = Math.min(b[1], at[1]);
            b[2] = Math.max(b[2], at[0]);
            b[3] = Math.max(b[3], at[1]);
        }
        return b;
    }
}
