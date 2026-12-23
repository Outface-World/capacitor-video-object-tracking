package io.github.sandman92.videoobjecttracking;

import java.util.List;

/**
 * One side of a track, frame by frame: the {@link Follower} and, with find-again, the detector's
 * checks while the subject is followed and its search once the subject is lost. Without
 * find-again a side ends at its first {@code lost} row. {@code TrackSide.swift} is the same on
 * iOS. Plain Java, so it runs under JUnit. {@code docs/how-it-works.md} → "Finding a subject again".
 */
final class TrackSide {

    /** A follower on {@code frame} for {@code box}, normalised to the frame. */
    interface Seeder {
        Follower seed(LumaFrame frame, float[] box);
    }

    /** Null for a track without find-again. */
    private final FindAgain find;
    private final Seeder seeder;
    /** Null while the subject is lost. */
    private Follower follower;
    private boolean ended = false;
    private long lostUs;
    /** When the detector last ran on this side, or the start frame's time. */
    private long ranUs;
    private int misses = 0;

    TrackSide(Follower follower, long seedUs, FindAgain find, Seeder seeder) {
        this.follower = follower;
        this.find = find;
        this.seeder = seeder;
        ranUs = seedUs;
    }

    /** Whether frames further on this side are still wanted. */
    boolean goesOn() {
        return !ended;
    }

    private boolean finding() {
        return find != null && find.on() && find.label() != null;
    }

    /** The row for {@code frame}, or null for a frame inside a gap or past the side's end. */
    TrackRow step(LumaFrame frame) throws InterruptedException {
        if (ended) return null;
        if (follower != null) return follow(frame);
        return look(frame);
    }

    private TrackRow follow(LumaFrame frame) throws InterruptedException {
        boolean on = follower.step(frame);
        TrackRow row = follower.row(frame.timeUs);
        if (!on) return lose(row);
        if (finding() && due(frame.timeUs)) {
            List<YoloxDecoder.Detection> found = find.detectNear(frame, row.values);
            if (found != null) {
                YoloxDecoder.Detection there = null;
                for (YoloxDecoder.Detection detection : found) {
                    if (FindAgain.onBox(FindAgain.boxOf(detection), row.values, find.wraps)) {
                        there = detection;
                        break;
                    }
                }
                if (there != null) {
                    misses = 0;
                    float[] look = find.look(frame, FindAgain.boxOf(there));
                    if (find.template.score(look) >= find.threshold) find.template.add(look);
                } else if (++misses >= FindAgain.MISSES) {
                    return lose(TrackRow.lost(frame.timeUs));
                }
            }
        }
        return row;
    }

    /** The subject is lost on {@code row}'s frame: look for it from here, or end the side. */
    private TrackRow lose(TrackRow row) {
        follower = null;
        if (finding()) {
            lostUs = row.timeUs;
            ranUs = row.timeUs;
        } else {
            ended = true;
        }
        return row;
    }

    private TrackRow look(LumaFrame frame) throws InterruptedException {
        if (!finding() || Math.abs(frame.timeUs - lostUs) > find.maxGapUs) {
            ended = true;
            return null;
        }
        if (!due(frame.timeUs)) return null;
        List<YoloxDecoder.Detection> found = find.detect(frame, find.label());
        if (found == null) {
            if (!finding()) ended = true;
            return null;
        }
        YoloxDecoder.Detection best = null;
        float[] bestLook = null;
        float bestScore = find.threshold;
        for (YoloxDecoder.Detection detection : found) {
            if (!find.label().equals(detection.label)) continue;
            float[] look = find.look(frame, FindAgain.boxOf(detection));
            float score = find.template.score(look);
            if (score >= bestScore) {
                bestScore = score;
                best = detection;
                bestLook = look;
            }
        }
        if (best == null) return null;
        Follower next = seeder.seed(frame, FindAgain.boxOf(best));
        if (next.nothingToFollow() != SubjectTracker.FOLLOWABLE) return null;
        follower = next;
        misses = 0;
        find.template.add(bestLook);
        // On the sphere the follower gives the row its direction and field of view.
        if (find.wraps) return next.row(frame.timeUs).recovered(bestScore);
        return TrackRow.recovered(frame.timeUs, FindAgain.boxOf(best), bestScore);
    }

    /** Whether the detector is due on a frame at {@code timeUs}, either side of the start frame. Marks it run. */
    private boolean due(long timeUs) {
        if (Math.abs(timeUs - ranUs) < FindAgain.CHECK_US - FindAgain.CHECK_SLACK_US) return false;
        ranUs = timeUs;
        return true;
    }
}
