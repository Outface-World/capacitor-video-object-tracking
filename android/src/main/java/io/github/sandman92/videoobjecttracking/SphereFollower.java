package io.github.sandman92.videoobjecttracking;

/**
 * Follows a subject over the sphere of an equirectangular video: the tracker runs on a flat view
 * cut round the subject from each frame, and the view turns after it. Plain Java, so it runs
 * under JUnit. {@code SphereFollower.swift} is the same on iOS. {@code docs/how-it-works.md} →
 * "360° video".
 */
final class SphereFollower implements Follower {

    /** The view's side, pixels. */
    static final int VIEW_SIZE = 480;
    /** The view is this many times as wide as the subject, as an angle, within the bounds below. */
    static final double VIEW_PER_SUBJECT = 2;
    static final double MIN_VIEW_DEG = 60;
    static final double MAX_VIEW_DEG = 120;
    /** The view turns once the subject's centre is this far from its middle, pixels. */
    static final double TURN_AFTER = VIEW_SIZE / 8.0;
    /**
     * Within this pitch of the horizon the view turns upright, so a subject standing upright
     * stays so in it. Nearer the points overhead and underfoot it turns the shortest way.
     */
    static final double UPRIGHT_WITHIN = 75;

    private final SubjectTracker tracker;
    private final boolean isBox;
    private Sphere.View view;
    /** The equirectangular frame it is on, drawn again when the view turns. */
    private LumaFrame frame;

    /** {@code coords} as {@link TrackRun} takes them, normalised to the equirectangular frame. */
    SphereFollower(LumaFrame seed, float[] coords, boolean isBox) {
        this.isBox = isBox;
        Sphere.Region region = isBox ? Sphere.region(coords[0], coords[1], coords[2], coords[3]) : Sphere.points(coords);
        double fov = Math.max(MIN_VIEW_DEG, Math.min(MAX_VIEW_DEG, VIEW_PER_SUBJECT * region.sizeDeg));
        view = Sphere.View.look(region.centre, VIEW_SIZE, VIEW_SIZE, fov);
        frame = seed;
        OpticalFlow.Pyramid pyramid = new OpticalFlow.Pyramid(view.render(seed));
        if (isBox) {
            float[] box = Sphere.viewBox(view, region);
            // A box reaching behind the view's side is held to the view.
            if (box == null) box = new float[] { -0.5f, -0.5f, VIEW_SIZE, VIEW_SIZE };
            tracker = SubjectTracker.forBoxAroundSubject(pyramid, box[0], box[1], box[2], box[3]);
        } else {
            float[] points = new float[coords.length];
            double[] at = new double[2];
            for (int i = 0; i < region.outline.length; i++) {
                view.project(region.outline[i], at);
                points[2 * i] = (float) at[0];
                points[2 * i + 1] = (float) at[1];
            }
            tracker = SubjectTracker.forPoints(pyramid, points);
        }
    }

    @Override
    public int nothingToFollow() {
        return tracker.nothingToFollow();
    }

    @Override
    public boolean step(LumaFrame next) {
        boolean on = tracker.step(new OpticalFlow.Pyramid(view.render(next)));
        frame = next;
        if (on) turn();
        return on;
    }

    /** The direction of the subject's centre: the box's, or the mean of the points still followed. */
    private double[] centre() {
        if (isBox) return view.ray(tracker.x(0), tracker.y(0));
        double[] sum = new double[3];
        for (int i = 0; i < tracker.count(); i++) {
            if (!tracker.alive(i)) continue;
            double[] d = view.ray(tracker.x(i), tracker.y(i));
            sum[0] += d[0];
            sum[1] += d[1];
            sum[2] += d[2];
        }
        double[] centre = Sphere.unit(sum);
        return centre != null ? centre : view.forward;
    }

    /** Point the view at the subject once it has drifted from the middle, carrying the tracker over. */
    private void turn() {
        double[] at = new double[2];
        double[] centre = centre();
        if (!view.project(centre, at)) return;
        if (Math.hypot(at[0] - view.centreX(), at[1] - view.centreY()) <= TURN_AFTER) return;
        Sphere.View from = view;
        Sphere.View to = Math.abs(Sphere.pitch(centre)) < UPRIGHT_WITHIN ? view.uprightAt(centre) : view.turnedTo(centre);
        tracker.move(
            (xy) -> {
                for (int i = 0; i < xy.length / 2; i++) {
                    if (to.project(from.ray(xy[2 * i], xy[2 * i + 1]), at)) {
                        xy[2 * i] = (float) at[0];
                        xy[2 * i + 1] = (float) at[1];
                    }
                }
            },
            new OpticalFlow.Pyramid(to.render(frame))
        );
        view = to;
    }

    @Override
    public TrackRow row(long timeUs) {
        int count = tracker.count();
        boolean[] tracked = new boolean[count];
        for (int i = 0; i < count; i++) tracked[i] = tracker.alive(i);
        if (!tracker.anyAlive()) return TrackRow.sphere(timeUs, isBox, new float[isBox ? 4 : 2 * count], tracked, 0f, null);
        double[] centre = centre();
        double fov;
        float[] values;
        if (isBox) {
            float cx = tracker.x(0);
            float cy = tracker.y(0);
            float w = tracker.boxWidth();
            float h = tracker.boxHeight();
            double[] box = Sphere.frameBox(view, cx, cy, w, h);
            values = new float[] { (float) wrapped(box[0]), (float) box[1], (float) box[2], (float) box[3] };
            fov = Sphere.boxFieldOfView(centre, view, cx, cy, w, h);
        } else {
            values = new float[2 * count];
            int alive = 0;
            double[][] followed = new double[count][];
            for (int i = 0; i < count; i++) {
                if (!tracked[i]) continue;
                double[] d = view.ray(tracker.x(i), tracker.y(i));
                followed[alive++] = d;
                values[2 * i] = (float) wrapped((Sphere.yaw(d) + 180) / 360);
                values[2 * i + 1] = (float) ((90 - Sphere.pitch(d)) / 180);
            }
            fov = Sphere.fieldOfView(centre, java.util.Arrays.copyOf(followed, alive));
        }
        return TrackRow.sphere(timeUs, isBox, values, tracked, tracker.confidence(), new double[] {
            Sphere.yaw(centre),
            Sphere.pitch(centre),
            fov
        });
    }

    /** A left edge held below 1 once rounded to a 100,000th: 1 is the frame's left edge again. */
    private static double wrapped(double x) {
        return x >= 1 - 5e-6 ? 0 : x;
    }

    SubjectTracker tracker() {
        return tracker;
    }

    /** The view it is on, for the tests. */
    Sphere.View view() {
        return view;
    }
}
