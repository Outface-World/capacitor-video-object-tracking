package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Find-again on an equirectangular scene with a scripted detector ({@link SphereScene.Path#COVER}):
 * the card is lost behind a cover, found again across the left and right edge, and followed on,
 * both ways from the start frame, with a dark patch of another look across the edge left alone;
 * and the box sums that wrap round the sphere. {@code SphereFindAgainTests.swift} runs the same
 * cases on iOS.
 */
public class SphereFindAgainTest {

    static final int WIDTH = 1280;
    static final int HEIGHT = 640;
    static final int FRAMES = 241;
    static final String LABEL = "thing";

    /** The scripted detector's calls: each whole-frame look and each look round a box. */
    private static final class Script implements FindAgain.Detector {

        final SphereScene scene;
        final List<Long> whole = new ArrayList<>();
        final List<float[]> near = new ArrayList<>();

        Script(SphereScene scene) {
            this.scene = scene;
        }

        @Override
        public List<YoloxDecoder.Detection> detect(LumaFrame frame, String label) {
            whole.add(frame.timeUs);
            return detections(frame, label);
        }

        @Override
        public List<YoloxDecoder.Detection> detectNear(LumaFrame frame, String label, float[] box) {
            near.add(box.clone());
            return detections(frame, label);
        }

        /** The card where at least half of it is in view, and the patch, both named {@link #LABEL}. */
        List<YoloxDecoder.Detection> detections(LumaFrame frame, String label) {
            List<YoloxDecoder.Detection> found = new ArrayList<>();
            if (label != null && !LABEL.equals(label)) return found;
            int f = frameAt(frame.timeUs);
            if (scene.visible(f) >= 0.5) found.add(detection(scene.box(f), 0.9f));
            found.add(detection(SphereScene.secondBox(), 0.8f));
            return found;
        }
    }

    private static YoloxDecoder.Detection detection(double[] box, float confidence) {
        return new YoloxDecoder.Detection(LABEL, confidence, (float) box[0], (float) box[1], (float) box[2], (float) box[3]);
    }

    private static int frameAt(long timeUs) {
        return (int) Math.round((timeUs * SphereScene.FPS) / 1e6);
    }

    private static float[] floats(double[] values) {
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) out[i] = (float) values[i];
        return out;
    }

    private static List<TrackRow> rows(SphereScene scene, int seed, Script script) throws Exception {
        TrackRun run = new TrackRun(
            scene::reader,
            floats(scene.box(seed)),
            true,
            true,
            scene.timeUs(seed),
            0,
            Long.MAX_VALUE,
            TrackRun.BUFFER_BYTES
        ).findAgain(new TrackRun.FindAgainSettings(script, LABEL, FindAgain.DEFAULT_THRESHOLD, Long.MAX_VALUE));
        return run
            .run(
                new TrackRun.Listener() {
                    @Override
                    public boolean stopped() {
                        return false;
                    }

                    @Override
                    public void progress(double done) {}
                }
            )
            .rows();
    }

    private static String state(TrackRow row) {
        return row.recovered ? "recovered" : row.anyTracked() ? "tracked" : "lost";
    }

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
        assertNotNull("a " + state + " row", found);
        return found;
    }

    private static TrackRow rowAt(List<TrackRow> rows, long timeUs) {
        TrackRow nearest = null;
        for (TrackRow row : rows) if (nearest == null || Math.abs(row.timeUs - timeUs) < Math.abs(nearest.timeUs - timeUs)) nearest = row;
        return nearest;
    }

    /** Whether the centre of {@code row}'s box lies inside {@code truth}, a turn either way round included. */
    private static boolean centreInside(TrackRow row, double[] truth) {
        double cx = row.values[0] + row.values[2] / 2;
        double cy = row.values[1] + row.values[3] / 2;
        if (cy < truth[1] || cy > truth[1] + truth[3]) return false;
        for (int turn = -1; turn <= 1; turn++) if (cx + turn >= truth[0] && cx + turn <= truth[0] + truth[2]) return true;
        return false;
    }

    private static int firstFrame(SphereScene scene, int from, int step, boolean hidden) {
        for (int f = from; f >= 0 && f < FRAMES; f += step) {
            if (hidden ? scene.visible(f) <= 1e-9 : scene.visible(f) >= 1 - 1e-9) return f;
        }
        return -1;
    }

    /** Lost within 0.5 s of hidden, found within 1 s of clear, on the card then and 1 s later; the patch never taken. */
    private static void holdsTheBounds(SphereScene scene, List<TrackRow> rows, int seed, boolean forward) {
        int step = forward ? 1 : -1;
        int hidden = firstFrame(scene, seed, step, true);
        int clear = firstFrame(scene, hidden, step, false);
        assertTrue("the card is hidden and clear again", hidden >= 0 && clear >= 0);
        TrackRow lost = only(rows, "lost");
        TrackRow recovered = only(rows, "recovered");
        assertTrue(
            "lost within 0.5 s of hidden",
            forward ? lost.timeUs <= scene.timeUs(hidden) + 500_000 : lost.timeUs >= scene.timeUs(hidden) - 500_000
        );
        assertTrue(
            "found within 1 s of clear",
            forward ? recovered.timeUs <= scene.timeUs(clear) + 1_000_000 : recovered.timeUs >= scene.timeUs(clear) - 1_000_000
        );
        assertTrue(forward ? recovered.timeUs > lost.timeUs : recovered.timeUs < lost.timeUs);
        for (TrackRow row : rows) {
            assertFalse(
                "no rows across the gap",
                forward
                    ? row.timeUs > lost.timeUs && row.timeUs < recovered.timeUs
                    : row.timeUs < lost.timeUs && row.timeUs > recovered.timeUs
            );
        }
        assertTrue("found on the card", centreInside(recovered, scene.box(frameAt(recovered.timeUs))));
        assertNotNull("the recovered row has its direction", recovered.sphere);
        assertTrue(recovered.confidence >= FindAgain.DEFAULT_THRESHOLD && recovered.confidence <= 1);
        long later = recovered.timeUs + step * 1_000_000L;
        TrackRow after = rowAt(rows, later);
        assertTrue("tracked 1 s after the recovered row", after.anyTracked() && Math.abs(after.timeUs - later) < 40_000);
        assertTrue("still on the card 1 s after", centreInside(after, scene.box(frameAt(after.timeUs))));
        double[] patch = SphereScene.secondBox();
        for (TrackRow row : rows) {
            if (!row.anyTracked()) continue;
            double cy = row.values[1] + row.values[3] / 2;
            assertFalse("never on the patch at " + row.timeUs, cy > patch[1]);
        }
    }

    @Test
    public void aCardLostBehindTheCoverIsFoundAgainAcrossTheEdge() throws Exception {
        SphereScene scene = new SphereScene(SphereScene.Path.COVER, WIDTH, HEIGHT, FRAMES);
        Script script = new Script(scene);
        List<TrackRow> rows = rows(scene, 0, script);
        assertEquals(List.of("tracked", "lost", "recovered", "tracked"), shape(rows));
        holdsTheBounds(scene, rows, 0, true);
        TrackRow recovered = only(rows, "recovered");
        assertTrue("the recovered box runs on past the right edge", recovered.values[0] + recovered.values[2] > 1);
        assertTrue("its x is below 1", recovered.values[0] >= 0 && recovered.values[0] < 1);
        boolean acrossLater = false;
        for (TrackRow row : rows) if (row.timeUs > recovered.timeUs && row.anyTracked() && row.values[0] < 0.5) acrossLater = true;
        assertTrue("followed on onto the left of the frame", acrossLater);
        assertFalse("the detector looked round the followed box", script.near.isEmpty());
        long lostUs = only(rows, "lost").timeUs;
        boolean lookedWhole = false;
        for (long t : script.whole) if (t > lostUs && t <= recovered.timeUs) lookedWhole = true;
        assertTrue("the detector looked over the whole frame once the card was lost", lookedWhole);
    }

    @Test
    public void itWorksTheSameBackwardsAcrossTheEdgeBeforeTheCover() throws Exception {
        SphereScene scene = new SphereScene(SphereScene.Path.COVER, WIDTH, HEIGHT, FRAMES);
        int seed = FRAMES - 1;
        List<TrackRow> rows = rows(scene, seed, new Script(scene));
        assertEquals(List.of("tracked", "recovered", "lost", "tracked"), shape(rows));
        holdsTheBounds(scene, rows, seed, false);
        boolean across = false;
        for (TrackRow row : rows) if (row.anyTracked() && row.values[0] + row.values[2] > 1) across = true;
        assertTrue("a followed box lay across the edge", across);
    }

    @Test
    public void boxesAcrossTheEdgeOverlapTheSameBoxOnTheOtherSide() {
        float[] right = { 0.97f, 0.4f, 0.06f, 0.1f };
        float[] left = { -0.03f, 0.4f, 0.06f, 0.1f };
        float[] leftWrapped = { 0.0f, 0.4f, 0.03f, 0.1f };
        assertEquals(0, FindAgain.iou(right, leftWrapped), 0);
        assertEquals(0.5f, FindAgain.iou(right, leftWrapped, true), 1e-5f);
        assertEquals(1f, FindAgain.iou(right, left, true), 1e-5f);
        assertFalse(FindAgain.onBox(new float[] { 0.995f, 0.4f, 0.01f, 0.1f }, leftWrapped));
        assertTrue(FindAgain.onBox(new float[] { 0.995f, 0.4f, 0.01f, 0.1f }, leftWrapped, true));
        assertFalse(
            "not on a flat video",
            FindAgain.onBox(new float[] { 0.995f, 0.4f, 0.01f, 0.1f }, new float[] { 0.5f, 0.4f, 0.1f, 0.1f }, true)
        );
        List<YoloxDecoder.Detection> found = List.of(new YoloxDecoder.Detection(LABEL, 0.9f, 0.98f, 0.4f, 0.05f, 0.1f));
        assertNull(FindAgain.under(found, new float[] { 0.0f, 0.4f, 0.03f, 0.1f }));
        assertNotNull(FindAgain.under(found, new float[] { 0.0f, 0.4f, 0.03f, 0.1f }, true));
    }

    @Test
    public void theViewRoundAFollowedSubjectIsTwiceItsSizeWithinItsBounds() {
        Sphere.View chair = SphereDetect.near(new float[] { 0.99f, 0.4167f, 0.0512f, 0.1667f }, 416, 416);
        Sphere.Region region = Sphere.region(0.99f, 0.4167f, 0.0512f, 0.1667f);
        assertEquals("pointed at the middle, across the edge", 0, Sphere.angle(chair.ray(207.5, 207.5), region.centre), 1e-6);
        assertEquals(2 * region.sizeDeg, fov(chair), 1e-6);
        assertEquals(SphereDetect.NEAR_MIN_DEG, fov(SphereDetect.near(new float[] { 0.5f, 0.5f, 0.005f, 0.01f }, 416, 416)), 1e-6);
        assertEquals(SphereDetect.VIEW_DEG, fov(SphereDetect.near(new float[] { 0.4f, 0.3f, 0.3f, 0.4f }, 416, 416)), 1e-6);
    }

    /** A view's angle across its shorter side, degrees. */
    private static double fov(Sphere.View view) {
        return (2 * Math.atan(Math.min(view.width, view.height) / 2.0 / view.focal)) / Sphere.RAD;
    }

    @Test
    public void whatLiesAcrossTheEdgeLooksAsItDoesInTheMiddle() {
        int w = 64;
        int h = 32;
        // A textured patch in colour across the edge, and the same frame turned half a turn round.
        byte[] y = new byte[w * h];
        int cw = LumaFrame.chromaWidth(w);
        int ch = LumaFrame.chromaHeight(h);
        byte[] u = new byte[cw * ch];
        byte[] v = new byte[cw * ch];
        for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) y[j * w + i] = (byte) (20 + ((i * 37 + j * 11) % 200));
        for (int j = 0; j < ch; j++) {
            for (int i = 0; i < cw; i++) {
                u[j * cw + i] = (byte) (90 + ((i * 13) % 60));
                v[j * cw + i] = (byte) (100 + ((j * 7 + i) % 50));
            }
        }
        LumaFrame frame = new LumaFrame(w, h, y, 0, u, v, new Letterbox.Matrix(Letterbox.Matrix.BT601, false));
        LumaFrame turned = new LumaFrame(
            w,
            h,
            roll(y, w, h, w / 2),
            0,
            roll(u, cw, ch, cw / 2),
            roll(v, cw, ch, cw / 2),
            new Letterbox.Matrix(Letterbox.Matrix.BT601, false)
        );
        float[] across = { 1 - 8f / w, 8f / h, 16f / w, 16f / h };
        float[] middle = { 0.5f - 8f / w, 8f / h, 16f / w, 16f / h };
        float[] wrapped = Appearance.of(frame, across, true);
        float[] plain = Appearance.of(turned, middle);
        assertEquals(plain.length, wrapped.length);
        for (int i = 0; i < plain.length; i++) assertEquals("bin " + i, plain[i], wrapped[i], 1e-6f);
        Appearance.Template template = new Appearance.Template();
        template.add(plain);
        assertTrue(template.score(wrapped) > 0.999f);
        assertTrue("the flat sum leaves out the left side", template.score(Appearance.of(frame, across)) < 0.999f);
    }

    /** {@code plane} turned {@code by} columns to the right, round the edge. */
    private static byte[] roll(byte[] plane, int w, int h, int by) {
        byte[] out = new byte[plane.length];
        for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) out[j * w + ((i + by) % w)] = plane[j * w + i];
        return out;
    }
}
