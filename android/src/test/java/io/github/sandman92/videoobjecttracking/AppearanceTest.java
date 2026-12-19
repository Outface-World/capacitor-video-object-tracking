package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The likeness find-again scores a detection by: the same look anywhere scores high, another look low. */
public class AppearanceTest {

    private static final int W = 64;
    private static final int H = 48;

    /** A frame of flat grey with a {@code side}-pixel patch at {@code (x, y)}: red over blue, or blue over red. */
    private static LumaFrame frame(int x, int y, int side, boolean redOnTop, boolean limited) {
        byte[] luma = new byte[W * H];
        byte[] u = new byte[LumaFrame.chromaWidth(W) * LumaFrame.chromaHeight(H)];
        byte[] v = new byte[u.length];
        java.util.Arrays.fill(luma, (byte) 90);
        java.util.Arrays.fill(u, (byte) 128);
        java.util.Arrays.fill(v, (byte) 128);
        for (int j = y; j < y + side; j++) {
            for (int i = x; i < x + side; i++) {
                boolean top = j < y + side / 2;
                boolean red = top == redOnTop;
                luma[j * W + i] = (byte) (red ? 80 : 40);
                int c = (j / 2) * LumaFrame.chromaWidth(W) + i / 2;
                u[c] = (byte) (red ? 100 : 200);
                v[c] = (byte) (red ? 210 : 110);
            }
        }
        return new LumaFrame(W, H, luma, 0, u, v, new Letterbox.Matrix(Letterbox.Matrix.BT709, !limited));
    }

    private static float[] box(int x, int y, int side) {
        return new float[] { (float) x / W, (float) y / H, (float) side / W, (float) side / H };
    }

    @Test
    public void theSameLookElsewhereScoresNearOne() {
        float[] here = Appearance.of(frame(4, 4, 16, true, false), box(4, 4, 16));
        float[] there = Appearance.of(frame(40, 26, 16, true, false), box(40, 26, 16));
        assertTrue(Appearance.likeness(here, there) > 0.99f);
    }

    @Test
    public void theSameColoursTheOtherWayUpScoreLow() {
        float[] here = Appearance.of(frame(4, 4, 16, true, false), box(4, 4, 16));
        float[] flipped = Appearance.of(frame(4, 4, 16, false, false), box(4, 4, 16));
        assertTrue(Appearance.likeness(here, flipped) < 0.2f);
    }

    @Test
    public void eachHalfSumsToOneAndAnEmptyBoxToNothing() {
        float[] look = Appearance.of(frame(4, 4, 16, true, false), box(4, 4, 16));
        float top = 0;
        float bottom = 0;
        for (int i = 0; i < Appearance.BINS; i++) {
            top += look[i];
            bottom += look[Appearance.BINS + i];
        }
        assertEquals(1f, top, 1e-4f);
        assertEquals(1f, bottom, 1e-4f);
        float[] empty = Appearance.of(frame(4, 4, 16, true, false), new float[] { 0.5f, 0.5f, 0f, 0f });
        assertEquals(0f, Appearance.likeness(empty, look), 0f);
    }

    @Test
    public void limitedRangeIsReadAsFullRange() {
        assertEquals(0, Appearance.fullLuma(16));
        assertEquals(255, Appearance.fullLuma(235));
        assertEquals(128, Appearance.fullChroma(128));
        assertEquals(255, Appearance.fullChroma(240));
        float[] limited = Appearance.of(frame(4, 4, 16, true, true), box(4, 4, 16));
        float[] full = Appearance.of(frame(4, 4, 16, true, false), box(4, 4, 16));
        // The same samples read in another range land in other bins.
        assertTrue(Appearance.likeness(limited, full) < 1f);
    }

    @Test
    public void theTemplateFollowsAGradualChangeAndForgetsSlowly() {
        Appearance.Template template = new Appearance.Template();
        float[] a = Appearance.of(frame(4, 4, 16, true, false), box(4, 4, 16));
        float[] b = Appearance.of(frame(4, 4, 16, false, false), box(4, 4, 16));
        assertEquals(0f, template.score(a), 0f);
        template.add(a);
        assertTrue(template.score(a) > 0.99f);
        template.add(b);
        float half = template.score(b);
        assertTrue(half > 0.5f && half < 0.9f);
        for (int i = 0; i < 40; i++) template.add(b);
        assertTrue(template.score(b) > 0.99f);
    }
}
