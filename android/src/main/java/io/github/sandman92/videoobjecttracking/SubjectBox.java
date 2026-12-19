package io.github.sandman92.videoobjecttracking;

import java.util.Arrays;

/**
 * Follows a box drawn loosely round a subject from frame to frame. Plain Java, so it runs under
 * JUnit. {@code SubjectBox.swift} is the same class on iOS: keep the two in step.
 * {@code docs/how-it-works.md} → "A box" says how it picks out the subject.
 */
final class SubjectBox {

    static final int GRID = SubjectTracker.BOX_GRID;
    static final int RADIUS = SubjectTracker.BOX_RADIUS;
    /** A point is dropped when its round trip misses by more than this, pixels. */
    static final float DROP_FB = 1.5f;
    /** Or when its patch correlates with the one it came from by less than this. */
    static final float DROP_NCC = 0.5f;
    /** Below this share of points left, the dropped ones are placed again. */
    static final float REFILL = 0.6f;
    /** The ring: a grid this many a side over the box grown to twice its size, less the box. */
    static final int RING_GRID = 8;
    /** Ring points that must be followed to say how the background moved. */
    static final int RING_MIN_POINTS = 8;
    /** A point moving otherwise than the background by more than this (pixels a frame, on average) is the subject's. */
    static final float MOVING = 0.3f;
    /** How much of a point's running measure carries over from one frame to the next. */
    static final float MEMORY = 0.85f;
    /** A subject is at least this many points, covering at least this share of the ellipse in the box. */
    static final int SUBJECT_MIN_POINTS = 4;
    static final float SUBJECT_MIN_SHARE = 0.1f;
    /** How fast a point's say falls off with its distance from the middle, as a share of the box's half-size. */
    static final float MIDDLE_SIGMA = 0.3f;
    /** Frames with a subject in them that settle whether the box is mostly background. */
    static final int DECIDE_STEPS = 5;
    /**
     * Frames from the seed in which that has to be settled: if nothing has moved otherwise by
     * then, the box is its subject, so someone passing through later is never taken for it.
     */
    static final int DECIDE_WITHIN = 30;

    /** Its size as drawn. */
    private final float drawnW;
    private final float drawnH;
    /** Its size along the view's sides: the box round the drawn box turned by {@link #turn}'s angle. */
    private float w;
    private float h;
    private float cx;
    private float cy;
    private final int n = GRID * GRID;
    /** Each point's place, pixels: {@code [x0, y0, …]}. */
    private final float[] place = new float[2 * n];
    private final boolean[] on = new boolean[n];
    /** Each point's say in the subject's move: how near the middle it was placed. */
    private final float[] say = new float[n];
    /** Each point's running measure of how far it moves otherwise than the background; a place's, across refills. */
    private final float[] moving = new float[n];
    /** Frames followed. */
    private int frames;
    /** The median correlation of the points followed in the last step, -1 to 1. */
    private float score = 1f;

    /** Set for a box drawn round its subject with background in its corners (a 360° view's box): it follows the subject once one moves. */
    private final boolean aroundSubject;
    private boolean settled;
    private boolean mostlyBackground;
    private int evidence;
    /** Summed over the evidence so far: how far the median move of all the points was from the background's, and from the subject's. */
    private float offBackground;
    private float offSubject;

    /** A box by its centre and size, pixels at the tracking size. */
    SubjectBox(float cx, float cy, float w, float h) {
        this(cx, cy, w, h, false);
    }

    SubjectBox(float cx, float cy, float w, float h, boolean aroundSubject) {
        this.aroundSubject = aroundSubject;
        this.cx = cx;
        this.cy = cy;
        this.drawnW = w;
        this.drawnH = h;
        this.w = w;
        this.h = h;
        for (int i = 0; i < n; i++) placePoint(i);
    }

    float x() {
        return cx;
    }

    float y() {
        return cy;
    }

    float width() {
        return w;
    }

    float height() {
        return h;
    }

    /** The median correlation of the points followed in the last step with the frame before; 1 at the seed. */
    float score() {
        return score;
    }

    /** Whether the box has settled as mostly background, following its subject alone. */
    boolean followsSubject() {
        return settled && mostlyBackground;
    }

    /** Whether it has settled which (for the tests). */
    boolean settled() {
        return settled;
    }

    private void placePoint(int i) {
        float x = cx - w / 2 + (((i % GRID) + 0.5f) * w) / GRID;
        float y = cy - h / 2 + ((i / GRID + 0.5f) * h) / GRID;
        place[2 * i] = x;
        place[2 * i + 1] = y;
        float u = (x - cx) / (w / 2);
        float v = (y - cy) / (h / 2);
        say[i] = (float) Math.exp(-(u * u + v * v) / (2 * MIDDLE_SIGMA * MIDDLE_SIGMA));
        // A point placed again keeps the running measure of its place in the box, which moves with the subject.
        on[i] = true;
    }

    /** Its centre and its points carried into another view; its size and what it has learnt stay. */
    void move(SubjectTracker.PointMap map) {
        float[] centre = { cx, cy };
        map.apply(centre);
        cx = centre[0];
        cy = centre[1];
        map.apply(place);
    }

    /**
     * Its subject seen turned by {@code roll} radians from the way it was drawn: its size becomes
     * the box round the drawn box turned so, always worked from the drawn size, so it never grows by steps.
     */
    void turn(double roll) {
        double cos = Math.abs(Math.cos(roll));
        double sin = Math.abs(Math.sin(roll));
        w = (float) (drawnW * cos + drawnH * sin);
        h = (float) (drawnW * sin + drawnH * cos);
    }

    /** How much a point at {@code (x, y)} covers of the ellipse in the box: 1 at the middle, 0 on its edge and beyond. */
    private float cover(float x, float y) {
        float u = (x - cx) / (w / 2);
        float v = (y - cy) / (h / 2);
        return Math.max(0, 1 - u * u - v * v);
    }

    /** Move on from {@code current} to {@code next}. Returns false once the box is lost. */
    boolean step(OpticalFlow.Pyramid current, OpticalFlow.Pyramid next) {
        int m = 0;
        int[] index = new int[n];
        for (int i = 0; i < n; i++) if (on[i]) index[m++] = i;
        float[] from = new float[2 * m];
        for (int k = 0; k < m; k++) {
            from[2 * k] = place[2 * index[k]];
            from[2 * k + 1] = place[2 * index[k] + 1];
        }
        float[] there = new float[2 * m];
        float[] back = new float[2 * m];
        boolean[] okThere = new boolean[m];
        boolean[] okBack = new boolean[m];
        OpticalFlow.track(current, next, from, there, okThere, RADIUS);
        OpticalFlow.track(next, current, there, back, okBack, RADIUS);

        // Lost when too few come back, or they disagree too much.
        boolean[] kept = new boolean[m];
        float[] fb = new float[m];
        float[] ncc = new float[m];
        int usable = 0;
        for (int k = 0; k < m; k++) {
            if (!okThere[k] || !okBack[k]) continue;
            fb[usable] = (float) Math.hypot(back[2 * k] - from[2 * k], back[2 * k + 1] - from[2 * k + 1]);
            ncc[usable] = OpticalFlow.ncc(
                current,
                from[2 * k],
                from[2 * k + 1],
                next,
                there[2 * k],
                there[2 * k + 1],
                SubjectTracker.NCC_RADIUS
            );
            kept[k] = fb[usable] <= DROP_FB && ncc[usable] >= DROP_NCC;
            usable++;
        }
        if (
            usable < SubjectTracker.BOX_MIN_POINTS ||
            SubjectTracker.median(fb, usable) > SubjectTracker.BOX_FB_MAX ||
            SubjectTracker.median(ncc, usable) < SubjectTracker.BOX_NCC_MIN
        ) {
            return false;
        }
        int alive = 0;
        for (int k = 0; k < m; k++) if (kept[k]) alive++;
        if (alive < 4) return false;
        score = SubjectTracker.median(ncc, usable);
        frames++;

        float[] dx = new float[alive];
        float[] dy = new float[alive];
        int a = 0;
        for (int k = 0; k < m; k++) {
            if (!kept[k]) continue;
            dx[a] = there[2 * k] - from[2 * k];
            dy[a] = there[2 * k + 1] - from[2 * k + 1];
            a++;
        }
        float shiftX = SubjectTracker.median(dx, alive);
        float shiftY = SubjectTracker.median(dy, alive);

        float[] background = !settled || mostlyBackground ? background(current, next) : null;
        if (background != null) {
            // The subject: what has lately moved otherwise than the background.
            float[] sx = new float[alive];
            float[] sy = new float[alive];
            float[] sw = new float[alive];
            int s = 0;
            float subjectCover = 0;
            float allCover = 0;
            for (int k = 0; k < m; k++) {
                if (!kept[k]) continue;
                int i = index[k];
                float mx = there[2 * k] - from[2 * k];
                float my = there[2 * k + 1] - from[2 * k + 1];
                moving[i] = MEMORY * moving[i] + (1 - MEMORY) * (float) Math.hypot(mx - background[0], my - background[1]);
                float c = cover(from[2 * k], from[2 * k + 1]);
                allCover += c;
                if (moving[i] <= MOVING) continue;
                subjectCover += c;
                sx[s] = mx;
                sy[s] = my;
                sw[s] = say[i];
                s++;
            }
            if (s >= SUBJECT_MIN_POINTS && subjectCover >= SUBJECT_MIN_SHARE * allCover) {
                float subjectX = weightedMedian(sx, sw, s);
                float subjectY = weightedMedian(sy, sw, s);
                if (!settled) {
                    offBackground += (float) Math.hypot(shiftX - background[0], shiftY - background[1]);
                    offSubject += (float) Math.hypot(shiftX - subjectX, shiftY - subjectY);
                    mostlyBackground = aroundSubject || offBackground < offSubject;
                    if (++evidence >= DECIDE_STEPS) settled = true;
                }
                if (mostlyBackground) {
                    shiftX = subjectX;
                    shiftY = subjectY;
                }
            }
        }

        if (!settled && frames >= DECIDE_WITHIN) {
            // Out of time: with nothing (or too little) moving otherwise so far, the box is its subject.
            settled = true;
            mostlyBackground = evidence > 0 && (aroundSubject || offBackground < offSubject);
        }

        float nx = cx + shiftX;
        float ny = cy + shiftY;
        if (nx < 0 || ny < 0 || nx > next.width() - 1 || ny > next.height() - 1) return false;
        cx = nx;
        cy = ny;
        for (int k = 0; k < m; k++) {
            int i = index[k];
            if (kept[k]) {
                place[2 * i] = there[2 * k];
                place[2 * i + 1] = there[2 * k + 1];
            } else {
                on[i] = false;
            }
        }
        if (alive < REFILL * n) {
            for (int i = 0; i < n; i++) if (!on[i]) placePoint(i);
        }
        return true;
    }

    /** How the ring round the box moved into {@code next}, {@code [dx, dy]}, or null if too little of it could be followed. */
    private float[] background(OpticalFlow.Pyramid current, OpticalFlow.Pyramid next) {
        float[] ring = new float[2 * RING_GRID * RING_GRID];
        int k = 0;
        for (int gy = 0; gy < RING_GRID; gy++) {
            for (int gx = 0; gx < RING_GRID; gx++) {
                float x = cx - w + ((gx + 0.5f) * 2 * w) / RING_GRID;
                float y = cy - h + ((gy + 0.5f) * 2 * h) / RING_GRID;
                if (Math.abs(x - cx) < w / 2 && Math.abs(y - cy) < h / 2) continue;
                if (x < 0 || y < 0 || x > current.width() - 1 || y > current.height() - 1) continue;
                ring[2 * k] = x;
                ring[2 * k + 1] = y;
                k++;
            }
        }
        if (k < RING_MIN_POINTS) return null;
        float[] points = Arrays.copyOf(ring, 2 * k);
        float[] moved = new float[2 * k];
        boolean[] ok = new boolean[k];
        OpticalFlow.track(current, next, points, moved, ok, RADIUS);
        float[] mx = new float[k];
        float[] my = new float[k];
        int followed = 0;
        for (int i = 0; i < k; i++) {
            if (!ok[i]) continue;
            mx[followed] = moved[2 * i] - points[2 * i];
            my[followed] = moved[2 * i + 1] - points[2 * i + 1];
            followed++;
        }
        if (followed < RING_MIN_POINTS) return null;
        return new float[] { SubjectTracker.median(mx, followed), SubjectTracker.median(my, followed) };
    }

    /** The weighted median of the first {@code n} values; the plain median if the weights are all 0. */
    static float weightedMedian(float[] values, float[] weights, int n) {
        Integer[] order = new Integer[n];
        double total = 0;
        for (int i = 0; i < n; i++) {
            order[i] = i;
            total += weights[i];
        }
        if (!(total > 0)) return SubjectTracker.median(values, n);
        Arrays.sort(order, (p, q) -> Float.compare(values[p], values[q]));
        double sum = 0;
        for (int k = 0; k < n; k++) {
            sum += weights[order[k]];
            if (sum >= total / 2) return values[order[k]];
        }
        return values[order[n - 1]];
    }
}
