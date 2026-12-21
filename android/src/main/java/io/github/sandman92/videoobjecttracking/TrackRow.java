package io.github.sandman92.videoobjecttracking;

/**
 * One sampled frame of a track: its time, where the box or each point is, and the tracker's
 * score. A row with nothing tracked is a {@code lost} row. A {@code recovered} row is a box found
 * again by the detector, its score the detection's likeness. Plain Java, so it runs under JUnit.
 */
final class TrackRow {

    /** Presentation time, microseconds. */
    final long timeUs;
    final boolean isBox;
    /**
     * Normalised to the frame as shown, from the top left: {@code [x, y, width, height]} for a
     * box, {@code [x0, y0, …]} for points. A lost point's values are unset.
     */
    final float[] values;
    /** Per point (a box has one): whether it is followed on this frame. */
    final boolean[] tracked;
    /** 0–1; 0 when nothing is tracked. */
    final float confidence;
    /**
     * For an equirectangular track, {@code [yaw, pitch, fieldOfView]} in degrees: the direction
     * of the subject's centre and the angle across the circle round it that holds the subject.
     * Null for a flat track and on a {@code lost} row.
     */
    final double[] sphere;
    /** The first row after a gap: a box the detector found again. */
    final boolean recovered;

    private TrackRow(long timeUs, boolean isBox, float[] values, boolean[] tracked, float confidence, double[] sphere, boolean recovered) {
        this.timeUs = timeUs;
        this.isBox = isBox;
        this.values = values;
        this.tracked = tracked;
        this.confidence = confidence;
        this.sphere = sphere;
        this.recovered = recovered;
    }

    /** A row of an equirectangular track, {@code values} normalised to the equirectangular frame. */
    static TrackRow sphere(long timeUs, boolean isBox, float[] values, boolean[] tracked, float confidence, double[] sphere) {
        return new TrackRow(timeUs, isBox, values, tracked, confidence, sphere, false);
    }

    /** A box's {@code lost} row. */
    static TrackRow lost(long timeUs) {
        return new TrackRow(timeUs, true, new float[4], new boolean[1], 0f, null, false);
    }

    /** A box found again at {@code box} ({@code [x, y, width, height]}, normalised), {@code likeness} its score. */
    static TrackRow recovered(long timeUs, float[] box, float likeness) {
        return new TrackRow(timeUs, true, box.clone(), new boolean[] { true }, likeness, null, true);
    }

    /** This row as the first after a gap, {@code likeness} its score. */
    TrackRow recovered(float likeness) {
        return new TrackRow(timeUs, isBox, values, tracked, likeness, sphere, true);
    }

    /** The row for {@code tracker} as it stands on the frame at {@code timeUs}, {@code width × height} pixels. */
    static TrackRow of(SubjectTracker tracker, long timeUs, int width, int height) {
        int count = tracker.count();
        boolean[] tracked = new boolean[count];
        float[] values;
        if (tracker.isBox) {
            tracked[0] = tracker.alive(0);
            float w = tracker.boxWidth();
            float h = tracker.boxHeight();
            // Pixel centres sit half a pixel in from the edges normalised coordinates count from.
            values = new float[] { (tracker.x(0) - w / 2 + 0.5f) / width, (tracker.y(0) - h / 2 + 0.5f) / height, w / width, h / height };
        } else {
            values = new float[2 * count];
            for (int i = 0; i < count; i++) {
                tracked[i] = tracker.alive(i);
                values[2 * i] = (tracker.x(i) + 0.5f) / width;
                values[2 * i + 1] = (tracker.y(i) + 0.5f) / height;
            }
        }
        return new TrackRow(timeUs, tracker.isBox, values, tracked, tracker.anyAlive() ? tracker.confidence() : 0f, null, false);
    }

    boolean anyTracked() {
        for (boolean t : tracked) if (t) return true;
        return false;
    }

    /** {@code value} to {@code digits} decimal places, trailing zeros dropped, as JSON. */
    static void number(StringBuilder out, double value, int digits) {
        long scale = 1;
        for (int i = 0; i < digits; i++) scale *= 10;
        long n = Math.round(value * scale);
        if (n < 0) {
            out.append('-');
            n = -n;
        }
        out.append(n / scale);
        long frac = n % scale;
        if (frac == 0) return;
        StringBuilder digitsOut = new StringBuilder(Long.toString(frac));
        while (digitsOut.length() < digits) digitsOut.insert(0, '0');
        int end = digitsOut.length();
        while (digitsOut.charAt(end - 1) == '0') end--;
        out.append('.').append(digitsOut, 0, end);
    }

    /** Positions to a 100,000th of the frame. */
    private static final int SPACE_DIGITS = 5;

    /** Directions and angles to a 1,000th of a degree. */
    private static final int ANGLE_DIGITS = 3;

    /** Milliseconds, to the microsecond. */
    static void timeMs(StringBuilder out, long timeUs) {
        number(out, timeUs / 1e3, 3);
    }

    /** The row as the {@code TrackRow} of the plugin's API. */
    void appendJson(StringBuilder out) {
        boolean any = anyTracked();
        out.append("{\"timeMs\":");
        timeMs(out, timeUs);
        out.append(",\"state\":\"")
            .append(recovered ? "recovered" : any ? "tracked" : "lost")
            .append("\",\"confidence\":");
        number(out, confidence, 3);
        if (isBox) {
            if (any) {
                out.append(",\"box\":{\"x\":");
                number(out, values[0], SPACE_DIGITS);
                out.append(",\"y\":");
                number(out, values[1], SPACE_DIGITS);
                out.append(",\"width\":");
                number(out, values[2], SPACE_DIGITS);
                out.append(",\"height\":");
                number(out, values[3], SPACE_DIGITS);
                out.append('}');
            }
        } else {
            out.append(",\"points\":[");
            for (int i = 0; i < tracked.length; i++) {
                if (i > 0) out.append(',');
                if (tracked[i]) {
                    out.append("{\"state\":\"tracked\",\"x\":");
                    number(out, values[2 * i], SPACE_DIGITS);
                    out.append(",\"y\":");
                    number(out, values[2 * i + 1], SPACE_DIGITS);
                    out.append('}');
                } else {
                    out.append("{\"state\":\"lost\"}");
                }
            }
            out.append(']');
        }
        if (any && sphere != null) {
            out.append(",\"yaw\":");
            number(out, sphere[0], ANGLE_DIGITS);
            out.append(",\"pitch\":");
            number(out, sphere[1], ANGLE_DIGITS);
            out.append(",\"fieldOfView\":");
            number(out, sphere[2], ANGLE_DIGITS);
        }
        out.append('}');
    }

    /** {@code rows} as a JSON array, in the order given. */
    static String json(Iterable<TrackRow> rows) {
        StringBuilder out = new StringBuilder("[");
        boolean first = true;
        for (TrackRow row : rows) {
            if (!first) out.append(',');
            first = false;
            row.appendJson(out);
        }
        return out.append(']').toString();
    }
}
