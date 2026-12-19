package io.github.sandman92.videoobjecttracking;

import java.util.ArrayList;
import java.util.List;

/**
 * A track's rows on both sides of the start frame, and the finished path as the plugin's API
 * returns it: every row in time order. Without find-again each side is an unbroken run from the
 * start frame that ends at the range's end or with one {@code lost} row; with it, a side has no
 * rows between a {@code lost} row and the {@code recovered} row that ends the gap. Plain Java, so it runs under JUnit.
 */
final class TrackPath {

    private final long startUs;
    /** The start frame's row first, then later frames in time order. */
    private final List<TrackRow> forward = new ArrayList<>();
    /** Frames before the start frame, latest first. */
    private final List<TrackRow> backward = new ArrayList<>();

    /** {@code startUs}: the start frame's own presentation time. */
    TrackPath(long startUs) {
        this.startUs = startUs;
    }

    void add(boolean isForward, TrackRow row) {
        (isForward ? forward : backward).add(row);
    }

    /** Every row, in time order. */
    List<TrackRow> rows() {
        List<TrackRow> rows = new ArrayList<>(backward.size() + forward.size());
        for (int k = backward.size() - 1; k >= 0; k--) rows.add(backward.get(k));
        rows.addAll(forward);
        return rows;
    }

    String toJson() {
        StringBuilder out = new StringBuilder("{\"startTimeMs\":");
        TrackRow.timeMs(out, startUs);
        return out.append(",\"rows\":").append(TrackRow.json(rows())).append('}').toString();
    }
}
