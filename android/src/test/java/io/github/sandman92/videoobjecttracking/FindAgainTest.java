package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Find-again over generated frames with a scripted detector: one {@code lost} row, no rows across
 * the gap, one {@code recovered} row on the subject and {@code tracked} rows after, both ways
 * from the start frame; the second object of another look left alone; the limit; the label of a
 * drawn box; and the detector failing or the track stopping while it runs. {@code
 * FindAgainTests.swift} runs the same cases on iOS.
 */
public class FindAgainTest {

    private static final FrameReader.Opener NONE = () -> {
        throw new FrameReader.Unreadable("not opened in this test");
    };

    /** What a run told its listener. */
    private static final class Heard implements TrackRun.Listener {

        final List<String> labels = new ArrayList<>();
        final List<String> off = new ArrayList<>();
        final List<TrackRow> streamed = new ArrayList<>();
        volatile boolean stop = false;

        @Override
        public void rows(boolean forward, List<TrackRow> batch) {
            streamed.addAll(batch);
        }

        boolean heardLost() {
            for (TrackRow row : streamed) if (!row.anyTracked()) return true;
            return false;
        }

        @Override
        public boolean stopped() {
            return stop;
        }

        @Override
        public void progress(double done) {}

        @Override
        public void label(String label) {
            labels.add(label);
        }

        @Override
        public void findAgainOff(String reason, String message) {
            assertFalse(message.isEmpty());
            off.add(reason);
        }
    }

    private static FindAgain.Detector scripted(CoverScene scene, AtomicInteger runs) {
        return (frame, label) -> {
            runs.incrementAndGet();
            return scene.detections(CoverScene.frameAt(frame.timeUs), label);
        };
    }

    private static TrackRun run(CoverScene scene, int startFrame, float[] box, FindAgain.Detector detector, String label, long maxGapUs) {
        TrackRun run = new TrackRun(NONE, box, true, CoverScene.timeUs(startFrame), 0, scene.durationUs(), TrackRun.BUFFER_BYTES);
        if (detector != null) run.findAgain(new TrackRun.FindAgainSettings(detector, label, FindAgain.DEFAULT_THRESHOLD, maxGapUs));
        return run;
    }

    private static String state(TrackRow row) {
        return row.recovered ? "recovered" : row.anyTracked() ? "tracked" : "lost";
    }

    /** The rows' states in time order, runs of tracked rows as one {@code tracked}. */
    private static List<String> shape(List<TrackRow> rows) {
        List<String> shape = new ArrayList<>();
        for (TrackRow row : rows) {
            String s = state(row);
            if (s.equals("tracked") && !shape.isEmpty() && shape.get(shape.size() - 1).equals("tracked")) continue;
            shape.add(s);
        }
        return shape;
    }

    private static TrackRow only(List<TrackRow> rows, String state) {
        TrackRow found = null;
        for (TrackRow row : rows) {
            if (state(row).equals(state)) {
                assertNull("one " + state + " row", found);
                found = row;
            }
        }
        assertTrue("a " + state + " row", found != null);
        return found;
    }

    private static boolean centreInside(TrackRow row, float[] truth) {
        float cx = row.values[0] + row.values[2] / 2;
        float cy = row.values[1] + row.values[3] / 2;
        return cx >= truth[0] && cx <= truth[0] + truth[2] && cy >= truth[1] && cy <= truth[1] + truth[3];
    }

    private static TrackRow rowAt(List<TrackRow> rows, long timeUs) {
        TrackRow nearest = null;
        for (TrackRow row : rows) if (nearest == null || Math.abs(row.timeUs - timeUs) < Math.abs(nearest.timeUs - timeUs)) nearest = row;
        return nearest;
    }

    /** Lost within 0.5 s of being hidden, found within 1 s of being back, on the subject then and 1 s later. */
    private static void holdsTheBounds(CoverScene scene, List<TrackRow> rows, boolean forward) {
        TrackRow lost = only(rows, "lost");
        TrackRow recovered = only(rows, "recovered");
        int lostFrame = CoverScene.frameAt(lost.timeUs);
        int foundFrame = CoverScene.frameAt(recovered.timeUs);
        if (forward) {
            int hidden = scene.firstHidden(0);
            int back = scene.firstBack(hidden);
            assertTrue("lost " + lostFrame + " within 0.5 s of hidden " + hidden, lost.timeUs <= CoverScene.timeUs(hidden) + 500_000);
            assertTrue("found " + foundFrame + " within 1 s of back " + back, recovered.timeUs <= CoverScene.timeUs(back) + 1_000_000);
            assertTrue(foundFrame > lostFrame);
        } else {
            assertTrue(foundFrame < lostFrame);
        }
        assertTrue("found on the subject", centreInside(recovered, scene.box(foundFrame)));
        assertTrue(recovered.confidence >= FindAgain.DEFAULT_THRESHOLD && recovered.confidence <= 1);
        YoloxDecoder.Detection detected = scene.detections(foundFrame, CoverScene.LABEL).get(0);
        assertEquals(
            "the recovered row's box is the detection's",
            java.util.Arrays.toString(FindAgain.boxOf(detected)),
            java.util.Arrays.toString(recovered.values)
        );
        long later = recovered.timeUs + (forward ? 1_000_000 : -1_000_000);
        TrackRow after = rowAt(rows, later);
        assertTrue("tracked 1 s after the recovered row", after.anyTracked() && Math.abs(after.timeUs - later) < 40_000);
        assertTrue("still on the subject 1 s after", centreInside(after, scene.box(CoverScene.frameAt(after.timeUs))));
    }

    @Test
    public void aSubjectHiddenAndBackIsLostOnceAndRecoveredForwards() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        AtomicInteger runs = new AtomicInteger();
        TrackPath path = run(scene, 0, scene.box(0), scripted(scene, runs), CoverScene.LABEL, Long.MAX_VALUE).run(scene, new Heard());
        List<TrackRow> rows = path.rows();
        assertEquals(List.of("tracked", "lost", "recovered", "tracked"), shape(rows));
        TrackRow lost = only(rows, "lost");
        TrackRow recovered = only(rows, "recovered");
        for (TrackRow row : rows) {
            assertFalse("no rows across the gap", row.timeUs > lost.timeUs && row.timeUs < recovered.timeUs);
        }
        holdsTheBounds(scene, rows, true);
        assertTrue("rows after it keep the detection's size", rows.get(rows.size() - 1).values[2] == recovered.values[2]);
        // About every 0.2 s of video, and once on the start frame for its look.
        assertTrue("the detector ran " + runs.get() + " times", runs.get() >= 18 && runs.get() <= 24);
    }

    @Test
    public void theLostRowIsStreamedBeforeTheSubjectIsLookedFor() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        Heard heard = new Heard();
        // Each detector run's time, and whether the listener had a lost row by then.
        List<long[]> runs = new ArrayList<>();
        FindAgain.Detector detector = (frame, label) -> {
            runs.add(new long[] { frame.timeUs, heard.heardLost() ? 1 : 0 });
            return scene.detections(CoverScene.frameAt(frame.timeUs), label);
        };
        TrackPath path = run(scene, 0, scene.box(0), detector, CoverScene.LABEL, Long.MAX_VALUE).run(scene, heard);
        TrackRow lost = only(path.rows(), "lost");
        TrackRow recovered = only(path.rows(), "recovered");
        int looked = 0;
        for (long[] at : runs) {
            if (at[0] <= lost.timeUs || at[0] > recovered.timeUs) continue;
            looked++;
            assertEquals("the lost row was heard before the run at " + at[0] + " µs", 1, at[1]);
        }
        assertTrue("the detector ran in the gap", looked > 1);
    }

    @Test
    public void itWorksTheSameBackwards() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        int start = 120;
        TrackPath path = run(scene, start, scene.box(start), scripted(scene, new AtomicInteger()), CoverScene.LABEL, Long.MAX_VALUE).run(
            scene,
            new Heard()
        );
        List<TrackRow> rows = path.rows();
        // In time order going back: tracked, recovered, a gap, lost, tracked to the start frame.
        assertEquals(List.of("tracked", "recovered", "lost", "tracked"), shape(rows));
        TrackRow lost = only(rows, "lost");
        TrackRow recovered = only(rows, "recovered");
        int hidden = -1;
        for (int f = start; f >= 0; f--) if (scene.visible(f) <= 0) {
            hidden = f;
            break;
        }
        int back = -1;
        for (int f = hidden; f >= 0; f--) if (scene.visible(f) >= 1) {
            back = f;
            break;
        }
        assertTrue("lost within 0.5 s of hidden", lost.timeUs >= CoverScene.timeUs(hidden) - 500_000);
        assertTrue("found within 1 s of back", recovered.timeUs >= CoverScene.timeUs(back) - 1_000_000);
        holdsTheBounds(scene, rows, false);
    }

    @Test
    public void aSubjectLostTwiceIsFoundTwice() throws Exception {
        CoverScene scene = new CoverScene(
            150,
            4,
            1.0f,
            new float[][] {
                { 40, 74 },
                { 98, 132 }
            },
            null
        );
        TrackPath path = run(scene, 0, scene.box(0), scripted(scene, new AtomicInteger()), CoverScene.LABEL, Long.MAX_VALUE).run(
            scene,
            new Heard()
        );
        assertEquals(List.of("tracked", "lost", "recovered", "tracked", "lost", "recovered", "tracked"), shape(path.rows()));
    }

    @Test
    public void theSecondObjectOfAnotherLookIsNotTakenForTheSubject() throws Exception {
        CoverScene scene = CoverScene.one(130, true);
        TrackPath path = run(scene, 0, scene.box(0), scripted(scene, new AtomicInteger()), CoverScene.LABEL, Long.MAX_VALUE).run(
            scene,
            new Heard()
        );
        List<TrackRow> rows = path.rows();
        assertEquals(List.of("tracked", "lost", "recovered", "tracked"), shape(rows));
        float secondX = scene.second[0] / CoverScene.W;
        for (TrackRow row : rows) {
            if (row.anyTracked()) assertFalse(
                "never on the second object",
                Math.abs(row.values[0] - secondX) < 0.02f && row.values[1] > 0.5f
            );
        }
        TrackRow recovered = only(rows, "recovered");
        assertTrue(centreInside(recovered, scene.box(CoverScene.frameAt(recovered.timeUs))));
    }

    @Test
    public void aSubjectThatNeverComesBackEndsAtItsLostRow() throws Exception {
        // The cover reaches the right edge: the square never comes out.
        CoverScene scene = new CoverScene(120, 10, 1.5f, new float[][] { { 70, 160 } }, new float[] { 20, 60 });
        AtomicInteger runs = new AtomicInteger();
        TrackPath path = run(scene, 0, scene.box(0), scripted(scene, runs), CoverScene.LABEL, Long.MAX_VALUE).run(scene, new Heard());
        List<TrackRow> rows = path.rows();
        assertEquals(List.of("tracked", "lost"), shape(rows));
        assertEquals("the lost row is the last", "lost", state(rows.get(rows.size() - 1)));
        // It looked to the end of the range.
        assertTrue(runs.get() >= 18);
    }

    @Test
    public void theLimitEndsTheSideAndTheOtherSideStillRuns() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        int start = 30;
        AtomicInteger runs = new AtomicInteger();
        // The square is out of sight for longer than 0.3 s.
        TrackPath path = run(scene, start, scene.box(start), scripted(scene, runs), CoverScene.LABEL, 300_000).run(scene, new Heard());
        List<TrackRow> rows = path.rows();
        assertEquals(List.of("tracked", "lost"), shape(rows));
        assertEquals("the backward side ran to the beginning", 0, rows.get(0).timeUs);
        TrackRow lost = only(rows, "lost");
        assertEquals("the lost row ends the path", lost, rows.get(rows.size() - 1));
        // Each loss has the whole limit: two covers, each crossed within it, are both found again.
        CoverScene twice = new CoverScene(
            150,
            4,
            3.0f,
            new float[][] {
                { 40, 70 },
                { 100, 130 }
            },
            null
        );
        TrackPath both = run(twice, 0, twice.box(0), scripted(twice, new AtomicInteger()), CoverScene.LABEL, 700_000).run(
            twice,
            new Heard()
        );
        assertEquals(List.of("tracked", "lost", "recovered", "tracked", "lost", "recovered", "tracked"), shape(both.rows()));
    }

    @Test
    public void aDrawnBoxTakesTheLabelOfTheDetectionUnderIt() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        Heard heard = new Heard();
        float[] loose = scene.box(0);
        loose[0] -= 0.02f;
        loose[2] += 0.04f;
        loose[3] += 0.05f;
        TrackPath path = run(scene, 0, loose, scripted(scene, new AtomicInteger()), null, Long.MAX_VALUE).run(scene, heard);
        assertEquals(List.of(CoverScene.LABEL), heard.labels);
        assertTrue(heard.off.isEmpty());
        assertTrue(shape(path.rows()).contains("recovered"));
    }

    @Test
    public void aDrawnBoxWithNothingUnderItTracksWithoutFindAgain() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        Heard heard = new Heard();
        float[] elsewhere = { 0.05f, 0.6f, 0.2f, 0.3f };
        AtomicInteger runs = new AtomicInteger();
        TrackPath with = run(scene, 0, elsewhere, scripted(scene, runs), null, Long.MAX_VALUE).run(scene, heard);
        TrackPath without = run(scene, 0, elsewhere, null, null, Long.MAX_VALUE).run(scene, new Heard());
        assertEquals(List.of(FindAgain.OFF_NO_DETECTION), heard.off);
        assertTrue(heard.labels.isEmpty());
        assertEquals("only the start frame", 1, runs.get());
        assertEquals(without.toJson(), with.toJson());
    }

    @Test
    public void aDetectionOfALabelTheModelLacksTracksWithoutFindAgain() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        Heard heard = new Heard();
        AtomicInteger runs = new AtomicInteger();
        // A detection from another model: this one never finds its label.
        TrackPath with = run(scene, 0, scene.box(0), scripted(scene, runs), "giraffe", Long.MAX_VALUE).run(scene, heard);
        TrackPath without = run(scene, 0, scene.box(0), null, null, Long.MAX_VALUE).run(scene, new Heard());
        assertEquals(List.of(FindAgain.OFF_NO_DETECTION), heard.off);
        assertEquals("only the start frame", 1, runs.get());
        assertEquals(without.toJson(), with.toJson());
    }

    @Test
    public void aDetectorThatFailsWhileLookingLeavesThePathEndedAndTheRunDone() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        Heard heard = new Heard();
        // Half a second into the stretch where the square is hidden, after its lost row.
        int looking = scene.firstHidden(0) + 15;
        FindAgain.Detector failing = (frame, label) -> {
            if (CoverScene.frameAt(frame.timeUs) > looking) throw new IllegalStateException("the model broke");
            return scene.detections(CoverScene.frameAt(frame.timeUs), label);
        };
        TrackPath path = run(scene, 0, scene.box(0), failing, CoverScene.LABEL, Long.MAX_VALUE).run(scene, heard);
        assertEquals(List.of(FindAgain.OFF_DETECTOR), heard.off);
        assertEquals(List.of("tracked", "lost"), shape(path.rows()));
    }

    @Test
    public void aDetectorThatFailsWhileTrackingLeavesThePlainTrack() throws Exception {
        CoverScene scene = CoverScene.one(60, false);
        Heard heard = new Heard();
        FindAgain.Detector failing = (frame, label) -> {
            if (frame.timeUs > 0) throw new IllegalStateException("the model broke");
            return scene.detections(0, label);
        };
        String with = run(scene, 0, scene.box(0), failing, CoverScene.LABEL, Long.MAX_VALUE).run(scene, heard).toJson();
        assertEquals(List.of(FindAgain.OFF_DETECTOR), heard.off);
        assertTrue(with.startsWith("{\"startTimeMs\":0"));
    }

    @Test
    public void aStopDuringADetectorRunIsAStopNotAFailure() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        Heard heard = new Heard();
        FindAgain.Detector stopping = (frame, label) -> {
            if (frame.timeUs > 1_000_000) {
                heard.stop = true;
                throw new IllegalStateException("closed under the run");
            }
            return scene.detections(CoverScene.frameAt(frame.timeUs), label);
        };
        try {
            run(scene, 0, scene.box(0), stopping, CoverScene.LABEL, Long.MAX_VALUE).run(scene, heard);
            fail("stopped");
        } catch (TrackRun.Stopped expected) {
            assertTrue(heard.off.isEmpty());
        }
    }

    @Test
    public void withoutFindAgainThePathEndsWhereTheTrackerLosesIt() throws Exception {
        CoverScene scene = CoverScene.one(130, false);
        List<String> shape = shape(run(scene, 0, scene.box(0), null, null, Long.MAX_VALUE).run(scene, new Heard()).rows());
        assertFalse(shape.contains("recovered"));
        assertTrue(shape.size() <= 2);
    }

    @Test
    public void theRecoveredRowReadsAsRecovered() {
        StringBuilder out = new StringBuilder();
        TrackRow.recovered(1_000_000, new float[] { 0.1f, 0.2f, 0.3f, 0.4f }, 0.8125f).appendJson(out);
        assertEquals(
            "{\"timeMs\":1000,\"state\":\"recovered\",\"confidence\":0.813,\"box\":{\"x\":0.1,\"y\":0.2,\"width\":0.3,\"height\":0.4}}",
            out.toString()
        );
        out.setLength(0);
        TrackRow.lost(2_000_000).appendJson(out);
        assertEquals("{\"timeMs\":2000,\"state\":\"lost\",\"confidence\":0}", out.toString());
    }
}
