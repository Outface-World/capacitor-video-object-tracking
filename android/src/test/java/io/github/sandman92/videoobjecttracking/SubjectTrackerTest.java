package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import org.junit.Test;

/**
 * The tracking core on synthetic footage: points and boxes follow moving
 * texture, stop for good where they lose it, and refuse what has nothing to
 * follow.
 */
public class SubjectTrackerTest {

    private static final int W = 640;
    private static final int H = 360;

    /** Smooth random texture: noise on a coarse grid, interpolated. */
    private static final class Texture {

        private final float[] grid;
        private final int cols;
        private final int rows;
        private static final int CELL = 6;

        Texture(long seed, int width, int height) {
            Random random = new Random(seed);
            cols = width / CELL + 3;
            rows = height / CELL + 3;
            grid = new float[cols * rows];
            for (int i = 0; i < grid.length; i++) grid[i] = 30 + random.nextInt(196);
        }

        float at(float x, float y) {
            float gx = Math.max(0, Math.min(cols - 1.001f, x / CELL + 1));
            float gy = Math.max(0, Math.min(rows - 1.001f, y / CELL + 1));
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

    private interface Picture {
        float at(int x, int y);
    }

    private static OpticalFlow.Pyramid frame(Picture picture, long timeUs) {
        byte[] data = new byte[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                data[y * W + x] = (byte) Math.max(0, Math.min(255, Math.round(picture.at(x, y))));
            }
        }
        return new OpticalFlow.Pyramid(new LumaFrame(W, H, data, timeUs));
    }

    /** The whole picture slid by {@code (dx, dy)}. */
    private static OpticalFlow.Pyramid shifted(Texture texture, float dx, float dy) {
        return frame((x, y) -> texture.at(x - dx, y - dy), 0);
    }

    /** A textured square of side {@code side} centred at {@code (cx, cy)}, on flat grey. */
    private static OpticalFlow.Pyramid square(Texture texture, float cx, float cy, float side) {
        float scale = side / 80f;
        return frame((x, y) -> {
            float u = (x - cx) / scale;
            float v = (y - cy) / scale;
            return Math.abs(u) <= 40 && Math.abs(v) <= 40 ? texture.at(u + 40, v + 40) : 128;
        }, 0);
    }

    @Test
    public void pointsFollowMovingTexture() {
        Texture texture = new Texture(1, W + 200, H + 200);
        float[] start = { 200, 100, 320, 180, 450, 250 };
        SubjectTracker tracker = SubjectTracker.forPoints(shifted(texture, 0, 0), start);
        assertEquals(SubjectTracker.FOLLOWABLE, tracker.nothingToFollow());
        for (int k = 1; k <= 20; k++) {
            assertTrue("frame " + k, tracker.step(shifted(texture, 2.5f * k, 1.2f * k)));
        }
        for (int i = 0; i < 3; i++) {
            assertTrue(tracker.alive(i));
            assertEquals(start[2 * i] + 50, tracker.x(i), 0.5);
            assertEquals(start[2 * i + 1] + 24, tracker.y(i), 0.5);
        }
    }

    @Test
    public void pointsFollowAFastMove() {
        // 12 px a frame at 360p is a limb swinging fast; the pyramid has to catch it.
        Texture texture = new Texture(2, W + 400, H);
        SubjectTracker tracker = SubjectTracker.forPoints(shifted(texture, 0, 0), new float[] { 300, 180 });
        for (int k = 1; k <= 10; k++) tracker.step(shifted(texture, 12f * k, 0));
        assertTrue(tracker.alive(0));
        assertEquals(420, tracker.x(0), 1.0);
    }

    @Test
    public void aPointOnFlatPaintHasNothingToFollow() {
        Texture texture = new Texture(3, W, H);
        // Textured on the left half, flat on the right.
        OpticalFlow.Pyramid seed = frame((x, y) -> x < W / 2 ? texture.at(x, y) : 90, 0);
        SubjectTracker tracker = SubjectTracker.forPoints(seed, new float[] { 100, 100, 500, 100, 150, 200 });
        assertEquals(1, tracker.nothingToFollow());
        // A straight edge alone can't be followed along its length either.
        OpticalFlow.Pyramid edge = frame((x, y) -> x < W / 2 ? 40 : 200, 0);
        assertEquals(0, SubjectTracker.forPoints(edge, new float[] { W / 2f, 100 }).nothingToFollow());
    }

    @Test
    public void pointsKeepGoingThroughNoiseAndALightChange() {
        Texture texture = new Texture(10, W + 100, H);
        Random grain = new Random(11);
        SubjectTracker tracker = SubjectTracker.forPoints(shifted(texture, 0, 0), new float[] { 200, 120, 400, 240 });
        for (int k = 1; k <= 15; k++) {
            float dx = 3f * k;
            float gain = 1f - 0.01f * k;
            assertTrue(
                "frame " + k,
                tracker.step(frame((x, y) -> gain * texture.at(x - dx, y) + 10 + 4 * (float) grain.nextGaussian(), 0))
            );
        }
        assertEquals(245, tracker.x(0), 0.75);
        assertEquals(445, tracker.x(1), 0.75);
    }

    @Test
    public void eachPointStopsOnItsOwnAndNeverComesBack() {
        Texture texture = new Texture(4, W, H);
        Texture other = new Texture(99, W, H);
        SubjectTracker tracker = SubjectTracker.forPoints(shifted(texture, 0, 0), new float[] { 100, 180, 500, 180 });
        // The right half is covered by something else: the second point is lost, the first goes on.
        assertTrue(tracker.step(frame((x, y) -> x < W / 2 ? texture.at(x, y) : other.at(x, y), 0)));
        assertTrue(tracker.alive(0));
        assertFalse(tracker.alive(1));
        // The cover goes again; the lost point stays lost.
        assertTrue(tracker.step(shifted(texture, 0, 0)));
        assertFalse(tracker.alive(1));
        // Everything changes: nothing is left.
        assertFalse(tracker.step(frame((x, y) -> other.at(x, y), 0)));
        assertFalse(tracker.anyAlive());
    }

    @Test
    public void aPointThatLeavesTheFrameIsLost() {
        Texture texture = new Texture(5, W + 200, H);
        SubjectTracker tracker = SubjectTracker.forPoints(shifted(texture, 0, 0), new float[] { 620, 180 });
        boolean on = true;
        for (int k = 1; k <= 10 && on; k++) on = tracker.step(shifted(texture, 4f * k, 0));
        assertFalse(on);
    }

    @Test
    public void aBoxFollowsItsSubject() {
        Texture texture = new Texture(6, 100, 100);
        SubjectTracker tracker = SubjectTracker.forBox(square(texture, 200, 180, 80), 160, 140, 80, 80);
        assertEquals(SubjectTracker.FOLLOWABLE, tracker.nothingToFollow());
        for (int k = 1; k <= 15; k++) assertTrue("frame " + k, tracker.step(square(texture, 200 + 4 * k, 180 - k, 80)));
        assertEquals(260, tracker.x(0), 1.5);
        assertEquals(165, tracker.y(0), 1.5);
        assertEquals(80, tracker.boxWidth(), 0);
        assertEquals(80, tracker.boxHeight(), 0);
    }

    @Test
    public void aBoxKeepsItsSizeAndItsCentreOnASubjectComingCloser() {
        // The path is the subject's centre, and a following shape keeps the size it was drawn at.
        Texture texture = new Texture(7, 100, 100);
        SubjectTracker tracker = SubjectTracker.forBox(square(texture, 320, 180, 80), 280, 140, 80, 80);
        float side = 80;
        for (int k = 1; k <= 10; k++) {
            side *= 1.03f;
            assertTrue("frame " + k, tracker.step(square(texture, 320, 180, side)));
        }
        assertEquals(80, tracker.boxWidth(), 0);
        assertEquals(80, tracker.boxHeight(), 0);
        assertEquals(320, tracker.x(0), 2);
        assertEquals(180, tracker.y(0), 2);
    }

    @Test
    public void aBoxOverNothingOrTooSmallHasNothingToFollow() {
        OpticalFlow.Pyramid flat = frame((x, y) -> 128, 0);
        assertEquals(SubjectTracker.THE_BOX, SubjectTracker.forBox(flat, 100, 100, 80, 80).nothingToFollow());
        Texture texture = new Texture(8, W, H);
        OpticalFlow.Pyramid busy = shifted(texture, 0, 0);
        assertEquals(SubjectTracker.THE_BOX, SubjectTracker.forBox(busy, 100, 100, 4, 40).nothingToFollow());
        assertEquals(SubjectTracker.FOLLOWABLE, SubjectTracker.forBox(busy, 100, 100, 40, 40).nothingToFollow());
    }

    @Test
    public void aBoxIsLostWhenItsSubjectGoes() {
        Texture texture = new Texture(9, 100, 100);
        SubjectTracker tracker = SubjectTracker.forBox(square(texture, 200, 180, 80), 160, 140, 80, 80);
        assertTrue(tracker.step(square(texture, 203, 180, 80)));
        assertFalse(tracker.step(frame((x, y) -> 128, 0)));
        // And stays lost when it comes back.
        assertFalse(tracker.step(square(texture, 203, 180, 80)));
    }

    @Test
    public void framesTurnUpright() {
        // 3 × 2:  a b c / d e f
        byte[] src = { 1, 2, 3, 4, 5, 6 };
        assertArrayEquals(new byte[] { 4, 1, 5, 2, 6, 3 }, FrameSource.rotate(src, 3, 2, 90));
        assertArrayEquals(new byte[] { 6, 5, 4, 3, 2, 1 }, FrameSource.rotate(src, 3, 2, 180));
        assertArrayEquals(new byte[] { 3, 6, 2, 5, 1, 4 }, FrameSource.rotate(src, 3, 2, 270));
        assertArrayEquals(src, FrameSource.rotate(src, 3, 2, 0));
    }

    @Test
    public void tenBitFramesAreReadByTheirHighByte() {
        // A 4 × 2 P010 Y plane: 16-bit little-endian, the value in the top ten bits,
        // rows padded to 10 bytes. Values 0, 256, 512 … 1023 (10-bit) read as their top 8 bits.
        int[] tenBit = { 0, 256, 512, 1023, 100, 200, 300, 400 };
        java.nio.ByteBuffer plane = java.nio.ByteBuffer.allocate(20);
        for (int i = 0; i < tenBit.length; i++) {
            int at = (i / 4) * 10 + (i % 4) * 2;
            int sample = tenBit[i] << 6;
            plane.put(at, (byte) (sample & 0xff));
            plane.put(at + 1, (byte) (sample >> 8));
        }
        byte[] out = FrameSource.downscale(plane, 10, 2, 1, 0, 0, 4, 2, 4, 2);
        for (int i = 0; i < tenBit.length; i++) assertEquals(tenBit[i] >> 2, out[i] & 0xff);
        // The low byte alone would be noise: here, the bottom bits shifted up.
        byte[] wrong = FrameSource.downscale(plane, 10, 2, 0, 0, 0, 4, 2, 4, 2);
        assertEquals((1023 << 6) & 0xff, wrong[3] & 0xff);
        // 8-bit frames are read as before, and halving averages 2 × 2 blocks.
        java.nio.ByteBuffer eight = java.nio.ByteBuffer.wrap(new byte[] { 10, 20, 30, 40, 50, 60, 70, 80 });
        assertArrayEquals(new byte[] { 35, 55 }, FrameSource.downscale(eight, 4, 1, 0, 0, 0, 4, 2, 2, 1));
    }

    /** The average of each block's samples, read one at a time: what downscale must equal. */
    private static byte[] averaged(java.nio.ByteBuffer y, int rowStride, int pixelStride, int highByte, int[] crop, int w, int h) {
        int left = crop[0],
            top = crop[1],
            right = crop[2],
            bottom = crop[3];
        byte[] scaled = new byte[w * h];
        float sx = (float) (right - left) / w,
            sy = (float) (bottom - top) / h;
        int stepX = Math.max(1, (int) sx),
            stepY = Math.max(1, (int) sy);
        for (int oy = 0; oy < h; oy++) for (int ox = 0; ox < w; ox++) {
            int sum = 0,
                n = 0;
            for (int dy = 0; dy < stepY; dy++) for (int dx = 0; dx < stepX; dx++) {
                int row = Math.min(top + (int) (oy * sy) + dy, bottom - 1) * rowStride;
                int at = row + Math.min(left + (int) (ox * sx) + dx, right - 1) * pixelStride + highByte;
                if (at < y.limit()) {
                    sum += y.get(at) & 0xff;
                    n++;
                }
            }
            scaled[oy * w + ox] = (byte) (n == 0 ? 0 : sum / n);
        }
        return scaled;
    }

    @Test
    public void aDecoderStallIsCountedInPollsSoAFrozenProcessIsNotOne() {
        // Ten seconds of polls with nothing taken or given is a stall.
        FrameSource.Stall idle = new FrameSource.Stall(0);
        long now = 0;
        for (; now <= FrameSource.STALL_MS; now += 10) assertFalse("at " + now, idle.poll(now));
        assertTrue(idle.poll(now));

        // A buffer taken or given starts the count again.
        idle.progressed();
        assertFalse(idle.poll(now + 10));

        // A process frozen for an hour between two polls has not stalled, however long it was.
        FrameSource.Stall frozen = new FrameSource.Stall(0);
        assertFalse(frozen.poll(5_000));
        assertFalse(frozen.poll(5_000 + 3_600_000));
        // The decoder still gets its ten seconds of polls after the thaw.
        long thawed = 5_000 + 3_600_000;
        for (long at = 10; at <= FrameSource.STALL_MS - 2 * FrameSource.Stall.POLL_MS; at += 10) assertFalse(frozen.poll(thawed + at));
        assertTrue(frozen.poll(thawed + FrameSource.STALL_MS + 10));
    }

    @Test
    public void downscaleAveragesEachBlockOfACroppedPaddedPlane() {
        java.util.Random random = new java.util.Random(7);
        // A cropped 8-bit plane, a 16-bit one, one scaled by a fraction, and one whose buffer ends before its last row does.
        int[][] cases = {
            // rowStride, pixelStride, highByte, left, top, right, bottom, w, h, bytes short of full
            { 70, 1, 0, 3, 2, 63, 38, 20, 12, 0 },
            { 140, 2, 1, 0, 0, 64, 36, 16, 9, 0 },
            { 64, 1, 0, 0, 0, 50, 31, 20, 12, 0 },
            { 64, 1, 0, 0, 0, 64, 36, 16, 9, 40 },
            { 64, 1, 0, 0, 0, 16, 9, 16, 9, 0 }
        };
        for (int[] c : cases) {
            byte[] bytes = new byte[c[0] * c[6] - c[9]];
            random.nextBytes(bytes);
            java.nio.ByteBuffer direct = java.nio.ByteBuffer.allocateDirect(bytes.length);
            direct.put(bytes).rewind();
            int[] crop = { c[3], c[4], c[5], c[6] };
            assertArrayEquals(
                averaged(direct, c[0], c[1], c[2], crop, c[7], c[8]),
                FrameSource.downscale(direct, c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8])
            );
            assertEquals("the caller's buffer is left where it was", 0, direct.position());
        }
    }

    @Test
    public void medianOfTheFirstN() {
        assertEquals(2f, SubjectTracker.median(new float[] { 3, 1, 2, 100 }, 3), 0);
        assertEquals(2.5f, SubjectTracker.median(new float[] { 4, 1, 3, 2 }, 4), 0);
    }
}
