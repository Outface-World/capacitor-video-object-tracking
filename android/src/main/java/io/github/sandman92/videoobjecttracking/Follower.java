package io.github.sandman92.videoobjecttracking;

import java.util.List;

/**
 * One side of a track, frame by frame: the tracker and, with find-again, the detector's checks
 * while the subject is followed and its search once the subject is lost. Without find-again a
 * side ends at its first {@code lost} row. {@code Follower.swift} is the same on iOS. Plain Java,
 * so it runs under JUnit. {@code docs/how-it-works.md} → "Finding a subject again".
 */
final class Follower {

    private final int width;
    private final int height;
    /** Null for a track without find-again. */
    private final FindAgain find;
    /** Null while the subject is lost. */
    private SubjectTracker tracker;
    private boolean ended = false;
    private long lostUs;
    /** When the detector last ran on this side, or the start frame's time. */
    private long ranUs;
    private int misses = 0;

    Follower(SubjectTracker tracker, long seedUs, int width, int height, FindAgain find) {
        this.tracker = tracker;
        this.width = width;
        this.height = height;
        this.find = find;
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
        OpticalFlow.Pyramid pyramid = new OpticalFlow.Pyramid(frame);
        if (tracker != null) return follow(frame, pyramid);
        return look(frame, pyramid);
    }

    private TrackRow follow(LumaFrame frame, OpticalFlow.Pyramid pyramid) throws InterruptedException {
        boolean on = tracker.step(pyramid);
        TrackRow row = TrackRow.of(tracker, frame.timeUs, width, height);
        if (!on) return lose(row);
        if (finding() && due(frame.timeUs)) {
            List<YoloxDecoder.Detection> found = find.detect(frame, find.label());
            if (found != null) {
                YoloxDecoder.Detection there = null;
                for (YoloxDecoder.Detection detection : found) {
                    if (FindAgain.onBox(FindAgain.boxOf(detection), row.values)) {
                        there = detection;
                        break;
                    }
                }
                if (there != null) {
                    misses = 0;
                    float[] look = Appearance.of(frame, FindAgain.boxOf(there));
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
        tracker = null;
        if (finding()) {
            lostUs = row.timeUs;
            ranUs = row.timeUs;
        } else {
            ended = true;
        }
        return row;
    }

    private TrackRow look(LumaFrame frame, OpticalFlow.Pyramid pyramid) throws InterruptedException {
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
            float[] look = Appearance.of(frame, FindAgain.boxOf(detection));
            float score = find.template.score(look);
            if (score >= bestScore) {
                bestScore = score;
                best = detection;
                bestLook = look;
            }
        }
        if (best == null) return null;
        // Pixel centres sit half a pixel in from the edges normalised coordinates count from.
        SubjectTracker next = SubjectTracker.forBox(
            pyramid,
            best.x * width - 0.5f,
            best.y * height - 0.5f,
            best.width * width,
            best.height * height
        );
        if (next.nothingToFollow() != SubjectTracker.FOLLOWABLE) return null;
        tracker = next;
        misses = 0;
        find.template.add(bestLook);
        return TrackRow.recovered(frame.timeUs, FindAgain.boxOf(best), bestScore);
    }

    /** Whether the detector is due on a frame at {@code timeUs}, either side of the start frame. Marks it run. */
    private boolean due(long timeUs) {
        if (Math.abs(timeUs - ranUs) < FindAgain.CHECK_US - FindAgain.CHECK_SLACK_US) return false;
        ranUs = timeUs;
        return true;
    }
}
