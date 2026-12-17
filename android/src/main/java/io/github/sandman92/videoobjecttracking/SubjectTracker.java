package io.github.sandman92.videoobjecttracking;

import java.util.Arrays;

/**
 * Follows a boxed subject, or up to three points, from frame to frame in one
 * direction. {@link TrackRun} runs one forwards and one
 * backwards from the seed frame.
 *
 * <p>A <b>point</b> follows the picture under it: a 15 px patch (at the
 * 360 px tracking size) tracked by {@link OpticalFlow}, then tracked back
 * again. It is lost, for good, the first frame the round trip misses by more
 * than {@link #POINT_FB_MAX} or the patch no longer looks like the one it
 * came from ({@link #POINT_NCC_MIN}), or it leaves the frame. Both checks
 * matter: given a frame where the picture has changed entirely, the flow
 * still settles on some look-alike nearby, and on synthetic texture a looser
 * pair (1.5 px, 0.5 over 9 px) let one point in seven through. It knows
 * nothing of joints: a point on a knee follows the cloth over the knee.
 *
 * <p>A <b>box</b> is followed by {@link SubjectBox}: a grid of points kept
 * on what they were placed on, the box moved by their median move, or, in a
 * box that is mostly background, by the move of what in it moves otherwise
 * than the background, weighted to the middle. It keeps the size it
 * was drawn at. Whether a box has anything to follow is asked here, of the
 * box as drawn.
 *
 * <p>Plain Java, no Android types, so it runs under JUnit.
 */
final class SubjectTracker {

    /** {@link #nothingToFollow()}: everything has something to follow. */
    static final int FOLLOWABLE = -2;
    /** {@link #nothingToFollow()}: the box has nothing to follow. */
    static final int THE_BOX = -1;

    static final int POINT_RADIUS = 7;
    static final float POINT_MIN_EIGEN = 6f;
    static final float POINT_FB_MAX = 1.0f;
    static final float POINT_NCC_MIN = 0.75f;
    /** Patch radius of a box's grid points' correlation. */
    static final int NCC_RADIUS = 4;

    static final int BOX_GRID = 10;
    static final int BOX_RADIUS = 5;
    static final float BOX_MIN_EIGEN = 6f;
    /** Grid points that must have texture at the seed, and come back each frame. */
    static final int BOX_MIN_POINTS = 10;
    static final float BOX_FB_MAX = 4f;
    static final float BOX_NCC_MIN = 0.3f;
    /** Smallest box side worth following, pixels at the tracking size. */
    static final float BOX_MIN_SIDE = 6f;

    final boolean isBox;
    private OpticalFlow.Pyramid current;
    /** Point centres (a box has one), pixels: {@code [x0, y0, …]}. */
    private final float[] position;
    private final boolean[] alive;
    /** Each point's patch correlation with the frame before, at its last step; 1 at the seed. */
    private final float[] score;
    private final float boxW;
    private final float boxH;
    /** The box's follower; null for points. */
    private final SubjectBox box;

    private SubjectTracker(OpticalFlow.Pyramid seed, float[] position, boolean isBox, float w, float h) {
        this.current = seed;
        this.position = position.clone();
        this.alive = new boolean[position.length / 2];
        Arrays.fill(alive, true);
        this.score = new float[alive.length];
        Arrays.fill(score, 1f);
        this.isBox = isBox;
        this.boxW = w;
        this.boxH = h;
        this.box = isBox ? new SubjectBox(position[0], position[1], w, h) : null;
    }

    /** A box from its top-left corner, pixels at the tracking size. */
    static SubjectTracker forBox(OpticalFlow.Pyramid seed, float x, float y, float w, float h) {
        return new SubjectTracker(seed, new float[] { x + w / 2, y + h / 2 }, true, w, h);
    }

    /** Points {@code [x0, y0, …]}, pixels at the tracking size. */
    static SubjectTracker forPoints(OpticalFlow.Pyramid seed, float[] points) {
        return new SubjectTracker(seed, points, false, 0, 0);
    }

    /**
     * Whether there is anything to follow on the seed frame: {@link #FOLLOWABLE},
     * {@link #THE_BOX}, or the index of the first point that has nothing.
     */
    int nothingToFollow() {
        if (isBox) {
            if (boxW < BOX_MIN_SIDE || boxH < BOX_MIN_SIDE) return THE_BOX;
            float[] grid = grid();
            int textured = 0;
            for (int i = 0; i < grid.length / 2; i++) {
                if (OpticalFlow.minEigen(current, grid[2 * i], grid[2 * i + 1], BOX_RADIUS) >= BOX_MIN_EIGEN) textured++;
            }
            return textured >= BOX_MIN_POINTS ? FOLLOWABLE : THE_BOX;
        }
        for (int i = 0; i < alive.length; i++) {
            if (OpticalFlow.minEigen(current, position[2 * i], position[2 * i + 1], POINT_RADIUS) < POINT_MIN_EIGEN) {
                return i;
            }
        }
        return FOLLOWABLE;
    }

    boolean alive(int i) {
        return alive[i];
    }

    boolean anyAlive() {
        for (boolean a : alive) if (a) return true;
        return false;
    }

    float x(int i) {
        return isBox ? box.x() : position[2 * i];
    }

    float y(int i) {
        return isBox ? box.y() : position[2 * i + 1];
    }

    float boxWidth() {
        return boxW;
    }

    float boxHeight() {
        return boxH;
    }

    /** For a box: whether it was found to be mostly background and follows its subject alone. */
    boolean followsSubject() {
        return isBox && box.followsSubject();
    }

    /**
     * The tracker's score for the frame it is on, 0–1: the box's median patch correlation with
     * the frame before, or the lowest correlation among the points still followed. 1 at the seed.
     */
    float confidence() {
        float lowest = 1f;
        if (isBox) {
            lowest = box.score();
        } else {
            for (int i = 0; i < alive.length; i++) if (alive[i]) lowest = Math.min(lowest, score[i]);
        }
        return Math.max(0f, Math.min(1f, lowest));
    }

    int count() {
        return alive.length;
    }

    /** Move on to {@code next}. Returns whether anything is still followed. */
    boolean step(OpticalFlow.Pyramid next) {
        if (isBox) stepBox(next);
        else stepPoints(next);
        current = next;
        return anyAlive();
    }

    private void stepPoints(OpticalFlow.Pyramid next) {
        int n = alive.length;
        float[] there = new float[2 * n];
        float[] back = new float[2 * n];
        boolean[] okThere = new boolean[n];
        boolean[] okBack = new boolean[n];
        OpticalFlow.track(current, next, position, there, okThere, POINT_RADIUS);
        OpticalFlow.track(next, current, there, back, okBack, POINT_RADIUS);
        for (int i = 0; i < n; i++) {
            if (!alive[i]) continue;
            float fb = (float) Math.hypot(back[2 * i] - position[2 * i], back[2 * i + 1] - position[2 * i + 1]);
            float ncc =
                okThere[i] && okBack[i] && fb <= POINT_FB_MAX
                    ? OpticalFlow.ncc(current, position[2 * i], position[2 * i + 1], next, there[2 * i], there[2 * i + 1], POINT_RADIUS)
                    : -1f;
            if (ncc >= POINT_NCC_MIN) {
                score[i] = ncc;
                position[2 * i] = there[2 * i];
                position[2 * i + 1] = there[2 * i + 1];
            } else {
                alive[i] = false;
            }
        }
    }

    private float[] grid() {
        float left = position[0] - boxW / 2;
        float top = position[1] - boxH / 2;
        float[] grid = new float[2 * BOX_GRID * BOX_GRID];
        int k = 0;
        for (int gy = 0; gy < BOX_GRID; gy++) {
            for (int gx = 0; gx < BOX_GRID; gx++) {
                grid[k++] = left + ((gx + 0.5f) * boxW) / BOX_GRID;
                grid[k++] = top + ((gy + 0.5f) * boxH) / BOX_GRID;
            }
        }
        return grid;
    }

    private void stepBox(OpticalFlow.Pyramid next) {
        if (alive[0] && !box.step(current, next)) alive[0] = false;
    }

    /** The median of the first {@code n} values (sorts a copy). */
    static float median(float[] values, int n) {
        float[] copy = Arrays.copyOf(values, n);
        Arrays.sort(copy);
        return n % 2 == 1 ? copy[n / 2] : 0.5f * (copy[n / 2 - 1] + copy[n / 2]);
    }
}
