package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import org.junit.Test;

/**
 * A box picks out its subject: in a box drawn loosely
 * round a player, mostly over still background, it follows what moves
 * otherwise than the background, and the thing nearer the middle when two
 * do; a box that is mostly its subject, or has nothing moving in it, moves
 * as a whole. Synthetic footage at the tracking size.
 */
public class SubjectBoxTest {

    private static final int W = 640;
    private static final int H = 360;

    /** Smooth random texture: noise on a coarse grid, interpolated. */
    private static final class Texture {

        private final float[] grid;
        private final int cols;
        private final int rows;
        private final int cell;

        Texture(long seed, int width, int height, int cell) {
            Random random = new Random(seed);
            this.cell = cell;
            cols = width / cell + 3;
            rows = height / cell + 3;
            grid = new float[cols * rows];
            for (int i = 0; i < grid.length; i++) grid[i] = 30 + random.nextInt(196);
        }

        float at(float x, float y) {
            float gx = Math.max(0, Math.min(cols - 1.001f, x / cell + 1));
            float gy = Math.max(0, Math.min(rows - 1.001f, y / cell + 1));
            int x0 = (int) gx;
            int y0 = (int) gy;
            float fx = gx - x0;
            float fy = gy - y0;
            float a = grid[y0 * cols + x0];
            float b = grid[y0 * cols + x0 + 1];
            float c = grid[(y0 + 1) * cols + x0];
            float d = grid[(y0 + 1) * cols + x0 + 1];
            return (a + (b - a) * fx) * (1 - fy) + (c + (d - c) * fx) * fy;
        }
    }

    /** Something textured, {@code side} square, with its centre at {@code (x, y)}. */
    private static final class Thing {

        final Texture texture;
        final float side;
        float x;
        float y;

        Thing(long seed, float side, float x, float y) {
            this.texture = new Texture(seed, (int) side + 20, (int) side + 20, 5);
            this.side = side;
            this.x = x;
            this.y = y;
        }

        boolean covers(int px, int py) {
            return Math.abs(px - x) <= side / 2 && Math.abs(py - y) <= side / 2;
        }

        float at(int px, int py) {
            return texture.at(px - x + side / 2, py - y + side / 2);
        }
    }

    /** The background slid by {@code (bx, by)}, with the things over it, the last on top. */
    private static OpticalFlow.Pyramid frame(Texture background, float bx, float by, Thing... things) {
        byte[] data = new byte[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                float v = background.at(x - bx + 100, y - by + 100);
                for (Thing t : things) if (t.covers(x, y)) v = t.at(x, y);
                data[y * W + x] = (byte) Math.max(0, Math.min(255, Math.round(v)));
            }
        }
        return new OpticalFlow.Pyramid(new LumaFrame(W, H, data, 0));
    }

    private static Texture background(long seed) {
        return new Texture(seed, W + 300, H + 300, 9);
    }

    @Test
    public void aLooseBoxFollowsWhatMovesInItNotTheStillBackground() {
        Texture still = background(1);
        Thing player = new Thing(2, 30, 320, 180);
        // Drawn 160 px square round a 30 px player: mostly background.
        OpticalFlow.Pyramid current = frame(still, 0, 0, player);
        SubjectBox box = new SubjectBox(320, 180, 160, 160);
        for (int k = 1; k <= 25; k++) {
            player.x += 2;
            player.y += 1;
            OpticalFlow.Pyramid next = frame(still, 0, 0, player);
            assertTrue("frame " + k, box.step(current, next));
            current = next;
        }
        assertTrue(box.followsSubject());
        assertEquals(370, box.x(), 3);
        assertEquals(205, box.y(), 3);
        // It keeps the size it was drawn at.
        assertEquals(160, box.width(), 0);
    }

    @Test
    public void ofTwoThingsMovingInTheBoxItFollowsTheOneNearerTheMiddle() {
        Texture still = background(3);
        // Drawn round both, its middle nearer the first.
        Thing near = new Thing(4, 30, 300, 180);
        Thing far = new Thing(5, 30, 380, 180);
        OpticalFlow.Pyramid current = frame(still, 0, 0, near, far);
        SubjectBox box = new SubjectBox(320, 180, 220, 220);
        for (int k = 1; k <= 25; k++) {
            near.x -= 1.5f;
            near.y -= 1;
            far.y += 2;
            OpticalFlow.Pyramid next = frame(still, 0, 0, near, far);
            assertTrue("frame " + k, box.step(current, next));
            current = next;
        }
        // Moved with the nearer one, by (-37.5, -25), not the other's (0, +50): to within a
        // quarter, as it is a frame behind at the start and its edges mix in some background.
        assertEquals(-37.5, box.x() - 320, 37.5 / 4);
        assertEquals(-25, box.y() - 180, 25 / 4f);
    }

    @Test
    public void itFollowsItsSubjectWhileTheCameraPans() {
        Texture scene = background(6);
        Thing player = new Thing(7, 30, 320, 180);
        OpticalFlow.Pyramid current = frame(scene, 0, 0, player);
        SubjectBox box = new SubjectBox(320, 180, 160, 160);
        for (int k = 1; k <= 25; k++) {
            // The background slides 1 px a frame to the right; the player goes up and left across it.
            player.x -= 1;
            player.y -= 1.5f;
            OpticalFlow.Pyramid next = frame(scene, k, 0, player);
            assertTrue("frame " + k, box.step(current, next));
            current = next;
        }
        assertEquals(320 - 25, box.x(), 3);
        assertEquals(180 - 37.5, box.y(), 3);
    }

    @Test
    public void aSubjectThatStopsIsStillFollowedWhereItStopped() {
        Texture still = background(8);
        Thing player = new Thing(9, 30, 300, 180);
        OpticalFlow.Pyramid current = frame(still, 0, 0, player);
        SubjectBox box = new SubjectBox(300, 180, 160, 160);
        for (int k = 1; k <= 40; k++) {
            if (k <= 20) player.x += 2;
            OpticalFlow.Pyramid next = frame(still, 0, 0, player);
            assertTrue("frame " + k, box.step(current, next));
            current = next;
        }
        assertEquals(340, box.x(), 3);
        assertEquals(180, box.y(), 3);
    }

    @Test
    public void aBoxThatIsMostlyItsSubjectMovesWithAllOfIt() {
        // The whole picture slides, as when the camera pans over a still scene:
        // nothing moves otherwise than the background, and the box goes with it.
        Texture scene = background(10);
        OpticalFlow.Pyramid current = frame(scene, 0, 0);
        SubjectBox box = new SubjectBox(320, 180, 100, 100);
        for (int k = 1; k <= 20; k++) {
            OpticalFlow.Pyramid next = frame(scene, 2.5f * k, -1f * k);
            assertTrue("frame " + k, box.step(current, next));
            current = next;
        }
        assertFalse(box.followsSubject());
        assertEquals(370, box.x(), 1);
        assertEquals(160, box.y(), 1);

        // A player filling a box drawn tight round them: the box is the subject, and moves with it.
        Texture still = background(11);
        Thing player = new Thing(12, 90, 320, 180);
        current = frame(still, 0, 0, player);
        SubjectBox tight = new SubjectBox(320, 180, 80, 80);
        for (int k = 1; k <= 20; k++) {
            player.x += 2;
            OpticalFlow.Pyramid next = frame(still, 0, 0, player);
            assertTrue("frame " + k, tight.step(current, next));
            current = next;
        }
        assertTrue(tight.settled());
        assertFalse(tight.followsSubject());
        assertEquals(360, tight.x(), 1.5);
    }

    @Test
    public void aBoxWithNothingMovingStaysPut() {
        Texture still = background(13);
        Thing player = new Thing(14, 30, 320, 180);
        OpticalFlow.Pyramid current = frame(still, 0, 0, player);
        SubjectBox box = new SubjectBox(320, 180, 160, 160);
        for (int k = 1; k <= SubjectBox.DECIDE_WITHIN; k++) {
            OpticalFlow.Pyramid next = frame(still, 0, 0, player);
            assertTrue(box.step(current, next));
            current = next;
        }
        // With nothing moving otherwise within its first frames, it has settled as its subject.
        assertTrue(box.settled());
        assertFalse(box.followsSubject());
        assertEquals(320, box.x(), 0.5);
        assertEquals(180, box.y(), 0.5);
    }

    @Test
    public void aBoxIsLostWhenMostOfItIsCoveredAtOnce() {
        Texture still = background(15);
        Thing player = new Thing(16, 90, 320, 180);
        OpticalFlow.Pyramid current = frame(still, 0, 0, player);
        SubjectBox box = new SubjectBox(320, 180, 80, 80);
        OpticalFlow.Pyramid next = frame(still, 0, 0, player);
        assertTrue(box.step(current, next));
        // Something else passes right over it, covering most of the box from one frame to the next.
        Thing passing = new Thing(17, 76, 322, 180);
        assertFalse(box.step(next, frame(still, 0, 0, player, passing)));
    }

    @Test
    public void someonePassingAStillSubjectIsNotTakenForIt() {
        // A loose box round a player standing still, and later someone crossing the lower half
        // of it: the box was settled as its subject before anything moved, so it stays.
        Texture still = background(18);
        Thing player = new Thing(19, 40, 320, 170);
        OpticalFlow.Pyramid current = frame(still, 0, 0, player);
        SubjectBox box = new SubjectBox(320, 170, 200, 200);
        Thing passing = new Thing(20, 40, 180, 230);
        for (int k = 1; k <= 105; k++) {
            OpticalFlow.Pyramid next;
            if (k > 20) {
                passing.x += 3;
                next = frame(still, 0, 0, player, passing);
            } else {
                next = frame(still, 0, 0, player);
            }
            if (!box.step(current, next)) break;
            current = next;
        }
        assertFalse(box.followsSubject());
        assertEquals(320, box.x(), 3);
        assertEquals(170, box.y(), 3);
    }

    @Test
    public void aLooseBoxOverPlainBackgroundFollowsItsSubject() {
        // Points over a plain gradient have nothing to follow and drop every frame; that is not
        // the box being covered, so it isn't lost.
        for (float side : new float[] { 60, 90, 130 }) {
            Thing player = new Thing(21, side, 300, 180);
            OpticalFlow.Pyramid current = plain(player);
            SubjectBox box = new SubjectBox(300, 180, 200, 200);
            for (int k = 1; k <= 30; k++) {
                player.x += 1.5f;
                OpticalFlow.Pyramid next = plain(player);
                assertTrue("side " + side + ", frame " + k, box.step(current, next));
                current = next;
            }
            assertEquals("side " + side, 345, box.x(), 3);
            assertEquals("side " + side, 180, box.y(), 3);
        }
    }

    /** A plain left-to-right gradient, with the thing over it. */
    private static OpticalFlow.Pyramid plain(Thing thing) {
        byte[] data = new byte[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                float v = thing.covers(x, y) ? thing.at(x, y) : 60 + (100f * x) / W;
                data[y * W + x] = (byte) Math.max(0, Math.min(255, Math.round(v)));
            }
        }
        return new OpticalFlow.Pyramid(new LumaFrame(W, H, data, 0));
    }

    @Test
    public void aPlayerWhoStartsMovingWithinTheFirstSecondIsFollowed() {
        // Still for the first 20 frames, then off: within the 30 frames the box has to settle in.
        Texture still = background(22);
        Thing player = new Thing(23, 30, 320, 180);
        OpticalFlow.Pyramid current = frame(still, 0, 0, player);
        SubjectBox box = new SubjectBox(320, 180, 160, 160);
        for (int k = 1; k <= 50; k++) {
            if (k > 20) {
                player.x += 2;
                player.y += 1;
            }
            OpticalFlow.Pyramid next = frame(still, 0, 0, player);
            assertTrue("frame " + k, box.step(current, next));
            current = next;
        }
        assertTrue(box.followsSubject());
        // Moved (60, 30) with the player, a few frames behind it at the start.
        assertEquals(60, box.x() - 320, 60 / 4f);
        assertEquals(30, box.y() - 180, 30 / 4f);
    }

    @Test
    public void aLooseBoxAtThePicturesEdgeStillFollowsItsSubject() {
        // Drawn over the left edge and in the top-left corner: the ring round
        // each is clipped to the picture, and what is left of it still says
        // how the background moved.
        float[][] where = {
            { 60, 180 },
            { 60, 60 }
        };
        for (float[] at : where) {
            Texture still = background(24);
            Thing player = new Thing(25, 30, at[0], at[1]);
            OpticalFlow.Pyramid current = frame(still, 0, 0, player);
            SubjectBox box = new SubjectBox(at[0], at[1], 160, 160);
            for (int k = 1; k <= 25; k++) {
                player.x += 2;
                player.y += 1;
                OpticalFlow.Pyramid next = frame(still, 0, 0, player);
                String step = "at " + at[0] + ", " + at[1] + ", frame " + k;
                assertTrue(step, box.step(current, next));
                current = next;
            }
            assertTrue(box.followsSubject());
            assertEquals("at " + at[0] + ", " + at[1], at[0] + 50, box.x(), 3);
            assertEquals("at " + at[0] + ", " + at[1], at[1] + 25, box.y(), 3);
        }
    }

    @Test
    public void theWeightedMedianFavoursTheHeavier() {
        float[] values = { 1, 2, 3, 10, 11 };
        assertEquals(3, SubjectBox.weightedMedian(values, new float[] { 1, 1, 1, 1, 1 }, 5), 0);
        assertEquals(10, SubjectBox.weightedMedian(values, new float[] { 0.1f, 0.1f, 0.1f, 5, 0.1f }, 5), 0);
        // All weightless: the plain median.
        assertEquals(3, SubjectBox.weightedMedian(values, new float[] { 0, 0, 0, 0, 0 }, 5), 0);
    }
}
