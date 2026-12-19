package io.github.sandman92.videoobjecttracking;

import java.util.ArrayList;
import java.util.List;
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
     * A box cut by its view's edge and a box from another view are one subject when this much of
     * the smaller lies in the larger: the box round a piece near a view's edge, where the view
     * stretches most, holds background the subject's box does not, so either may be the larger.
     */
    static final double CUT_INSIDE = 0.4;
    /**
     * Where one of two boxes from two views is cut by its view's edge, they are one subject only if
     * the smaller is more than this share of the larger: a box far smaller is a subject inside the
     * other (a bag on a person), while a piece's box, stretched near its view's edge, is within a
     * few times the subject's.
     */
    static final double PIECE_SIZE = 0.1;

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
     * Every subject on the sphere: the model's detections in each view, each subject once, the
     * most confident first and at most {@code maxResults}. {@code model} keeps only the labels
     * and confidence asked for.
     */
    static List<Found> detect(List<Sphere.View> views, Model model, int maxResults) throws Exception {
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
     * Each subject once, in two stages: boxes of one label grouped, then groups of different
     * labels joined where no view holds both. The first of a group, whole and nearest its view's
     * middle, stands for it with the label and confidence of its most confident. How-it-works →
     * "Merging".
     */
    static List<Found> merge(List<Found> all, int maxResults) {
        List<Found> order = new ArrayList<>(all);
        order.sort((a, b) -> a.whole != b.whole ? (a.whole ? -1 : 1) : Double.compare(a.offAxis, b.offAxis));
        Pair[][] pairs = pairs(order);
        List<List<Integer>> groups = oneLabelGroups(pairs);
        joinGroups(groups, pairs);
        List<Found> out = new ArrayList<>(groups.size());
        for (List<Integer> g : groups) {
            int first = g.get(0);
            int best = first;
            for (int i : g) {
                first = Math.min(first, i);
                if (order.get(i).confidence > order.get(best).confidence) best = i;
            }
            out.add(order.get(first).named(order.get(best).label, order.get(best).confidence));
        }
        out.sort((a, b) -> Float.compare(b.confidence, a.confidence));
        return out.size() > maxResults ? new ArrayList<>(out.subList(0, maxResults)) : out;
    }

    /** Every two of {@code order} compared; null on the diagonal. */
    private static Pair[][] pairs(List<Found> order) {
        int n = order.size();
        Pair[][] pairs = new Pair[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < i; j++) {
                pairs[i][j] = pair(order.get(i), order.get(j));
                pairs[j][i] = pairs[i][j];
            }
        }
        return pairs;
    }

    /** The first stage: each detection, in order, joins the group it overlaps best by the decoder's rule or as a piece of one label. */
    private static List<List<Integer>> oneLabelGroups(Pair[][] pairs) {
        List<List<Integer>> groups = new ArrayList<>();
        for (int i = 0; i < pairs.length; i++) {
            List<Integer> into = null;
            double bestIou = -1;
            for (List<Integer> g : groups) {
                double iou = joins(pairs, List.of(i), g, true);
                if (iou > bestIou) {
                    bestIou = iou;
                    into = g;
                }
            }
            if (into == null) {
                into = new ArrayList<>();
                groups.add(into);
            }
            into.add(i);
        }
        return groups;
    }

    /** The second stage: two groups join, the best pair first, while any pair can. */
    private static void joinGroups(List<List<Integer>> groups, Pair[][] pairs) {
        while (true) {
            int bestA = -1;
            int bestB = -1;
            double bestIou = -1;
            for (int a = 0; a < groups.size(); a++) {
                for (int b = a + 1; b < groups.size(); b++) {
                    double iou = joins(pairs, groups.get(a), groups.get(b), false);
                    if (iou > bestIou) {
                        bestIou = iou;
                        bestA = a;
                        bestB = b;
                    }
                }
            }
            if (bestA < 0) return;
            groups.get(bestA).addAll(groups.remove(bestB));
        }
    }

    /** Two detections' boxes compared in a view pointed between them. */
    private static final class Pair {

        final double iou;
        /** Whether they are one subject by the decoder's rule. */
        final boolean decoded;
        /** Whether one view holds both as two subjects: they are never one. */
        final boolean apart;
        /** Whether, from two views, one is cut by its view's edge and they are one subject by {@link #CUT_INSIDE} and {@link #PIECE_SIZE}. */
        final boolean piece;
        final boolean sameLabel;

        Pair(double iou, boolean decoded, boolean apart, boolean piece, boolean sameLabel) {
            this.iou = iou;
            this.decoded = decoded;
            this.apart = apart;
            this.piece = piece;
            this.sameLabel = sameLabel;
        }
    }

    private static Pair pair(Found a, Found b) {
        boolean sameLabel = a.label.equals(b.label);
        boolean oneView = a.view == b.view;
        double[] o = overlap(a, b);
        if (o == null) return new Pair(0, false, oneView, false, sameLabel);
        double iou = o[0] / (o[1] + o[2] - o[0]);
        boolean decoded = iou > ANY_LABEL_IOU || (sameLabel && iou > SAME_LABEL_IOU);
        double smaller = Math.min(o[1], o[2]);
        boolean piece = !oneView && !(a.whole && b.whole) && o[0] > CUT_INSIDE * smaller && smaller > PIECE_SIZE * Math.max(o[1], o[2]);
        return new Pair(iou, decoded, oneView && !decoded, piece, sameLabel);
    }

    /**
     * The best IoU of a pair that joins groups {@code g} and {@code h}, or -1 where none does or one
     * view holds a member of each as two subjects. With {@code oneLabel} a pair joins by the
     * decoder's rule or as a piece of one label; without, past {@link #SAME_LABEL_IOU} or as a piece.
     */
    private static double joins(Pair[][] pairs, List<Integer> g, List<Integer> h, boolean oneLabel) {
        double best = -1;
        for (int i : g) {
            for (int j : h) {
                Pair p = pairs[i][j];
                if (p.apart) return -1;
                boolean join = oneLabel ? p.decoded || (p.sameLabel && p.piece) : p.iou > SAME_LABEL_IOU || p.piece;
                if (join) best = Math.max(best, p.iou);
            }
        }
        return best;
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
