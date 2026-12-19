package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** A decoded frame turned upright and fitted into a model's input from its top left. */
public class LetterboxTest {

    private static final Letterbox.Matrix BT601 = new Letterbox.Matrix(Letterbox.Matrix.BT601, false);

    /** An 8-bit frame of {@code width × height}, each pixel's luma set by {@code luma}, chroma grey. */
    private static Letterbox.Yuv frame(int width, int height, int rotation, int[][] luma) {
        byte[] y = new byte[width * height];
        for (int r = 0; r < height; r++) for (int c = 0; c < width; c++) y[r * width + c] = (byte) luma[r][c];
        int cw = (width + 1) / 2;
        int ch = (height + 1) / 2;
        byte[] u = new byte[cw * ch];
        byte[] v = new byte[cw * ch];
        java.util.Arrays.fill(u, (byte) 128);
        java.util.Arrays.fill(v, (byte) 128);
        return new Letterbox.Yuv(width, height, y, width, 1, u, v, cw, 1, 0, rotation, BT601);
    }

    /** The blue value at {@code (x, y)} of a channels-last input of width {@code width}. */
    private static float blue(float[] out, int width, int x, int y) {
        return out[3 * (y * width + x)];
    }

    private static float shade(int luma) {
        return Math.max(0, Math.min(255, ((luma - 16) * 255f) / 219));
    }

    @Test
    public void aTurnedFrameIsReadUpright() {
        // Coded 4 × 2, shown 2 × 4 after a quarter turn clockwise: the coded bottom row is the shown left column.
        int[][] luma = {
            { 20, 40, 60, 80 },
            { 100, 120, 140, 160 }
        };
        int[] coded = new int[2];
        Letterbox.Yuv turned = frame(4, 2, 90, luma);
        assertEquals(2, turned.shownWidth());
        assertEquals(4, turned.shownHeight());
        Letterbox.codedAt(turned, 0, 0, coded);
        assertArrayEquals(new int[] { 0, 1 }, coded);
        Letterbox.codedAt(turned, 1, 3, coded);
        assertArrayEquals(new int[] { 3, 0 }, coded);
        Letterbox.codedAt(frame(4, 2, 180, luma), 0, 0, coded);
        assertArrayEquals(new int[] { 3, 1 }, coded);
        Letterbox.codedAt(frame(4, 2, 270, luma), 0, 0, coded);
        assertArrayEquals(new int[] { 3, 0 }, coded);

        float[] out = new float[3 * 2 * 4];
        Letterbox.fill(turned, 2, 4, false, out);
        assertEquals(shade(100), blue(out, 2, 0, 0), 0.01f);
        assertEquals(shade(20), blue(out, 2, 1, 0), 0.01f);
        assertEquals(shade(160), blue(out, 2, 0, 3), 0.01f);
        assertEquals(shade(80), blue(out, 2, 1, 3), 0.01f);
    }

    @Test
    public void aWideFrameFillsTheTopAndTheRestIsGrey() {
        int[][] luma = new int[2][4];
        for (int[] row : luma) java.util.Arrays.fill(row, 200);
        float[] out = new float[3 * 4 * 4];
        Letterbox.fill(frame(4, 2, 0, luma), 4, 4, false, out);
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                float want = y < 2 ? shade(200) : Letterbox.PAD;
                for (int c = 0; c < 3; c++) assertEquals(x + "," + y, want, out[3 * (y * 4 + x) + c], 0.01f);
            }
        }
    }

    @Test
    public void aTallFrameFillsTheLeft() {
        int[][] luma = new int[4][2];
        for (int[] row : luma) java.util.Arrays.fill(row, 60);
        float[] out = new float[3 * 4 * 4];
        Letterbox.fill(frame(2, 4, 0, luma), 4, 4, true, out);
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                float want = x < 2 ? shade(60) : Letterbox.PAD;
                for (int c = 0; c < 3; c++) assertEquals(x + "," + y, want, out[c * 16 + y * 4 + x], 0.01f);
            }
        }
    }

    @Test
    public void aLargerFrameIsAveragedDown() {
        // 4 × 4 in stripes of 0 and 200 luma, fitted to 2 × 2: each output pixel averages a stripe pair.
        int[][] luma = new int[4][4];
        for (int[] row : luma) for (int c = 0; c < 4; c++) row[c] = c % 2 == 0 ? 16 : 216;
        float[] out = new float[3 * 2 * 2];
        Letterbox.fill(frame(4, 4, 0, luma), 2, 2, false, out);
        for (int p = 0; p < 4; p++) assertEquals(shade(116), out[3 * p], 0.01f);
    }

    @Test
    public void coloursAreBlueGreenRed() {
        // BT.601 limited-range red: Y 81, Cb 90, Cr 240.
        byte[] y = { 81, 81, 81, 81 };
        byte[] u = { 90 };
        byte[] v = { (byte) 240 };
        Letterbox.Yuv red = new Letterbox.Yuv(2, 2, y, 2, 1, u, v, 1, 1, 0, 0, BT601);
        float[] out = new float[3 * 2 * 2];
        Letterbox.fill(red, 2, 2, false, out);
        assertEquals(0, out[0], 2f);
        assertEquals(0, out[1], 2f);
        assertEquals(255, out[2], 2f);
    }

    /** Blue, green and red of a 2 × 2 frame of one colour, converted with {@code matrix}. */
    private static float[] converted(int luma, int cb, int cr, Letterbox.Matrix matrix) {
        byte[] y = { (byte) luma, (byte) luma, (byte) luma, (byte) luma };
        Letterbox.Yuv frame = new Letterbox.Yuv(2, 2, y, 2, 1, new byte[] { (byte) cb }, new byte[] { (byte) cr }, 1, 1, 0, 0, matrix);
        float[] out = new float[3 * 2 * 2];
        Letterbox.fill(frame, 2, 2, false, out);
        return new float[] { out[0], out[1], out[2] };
    }

    @Test
    public void eachStandardsRedIsRed() {
        // Limited-range red in each standard: BT.709 Y 63, Cb 102, Cr 240; BT.2020 Y 74, Cb 97, Cr 240.
        float[] bt709 = converted(63, 102, 240, new Letterbox.Matrix(Letterbox.Matrix.BT709, false));
        assertArrayEquals(new float[] { 0, 0, 255 }, bt709, 3f);
        float[] bt2020 = converted(74, 97, 240, new Letterbox.Matrix(Letterbox.Matrix.BT2020, false));
        assertArrayEquals(new float[] { 0, 0, 255 }, bt2020, 3f);
        // Read as BT.601, BT.709's red is short of full red.
        assertEquals(233, converted(63, 102, 240, BT601)[2], 2f);
    }

    @Test
    public void fullRangeSamplesAreTakenAsTheyAre() {
        Letterbox.Matrix full = new Letterbox.Matrix(Letterbox.Matrix.BT601, true);
        assertArrayEquals(new float[] { 16, 16, 16 }, converted(16, 128, 128, full), 0.01f);
        assertArrayEquals(new float[] { 235, 235, 235 }, converted(235, 128, 128, full), 0.01f);
        assertArrayEquals(new float[] { 0, 0, 0 }, converted(16, 128, 128, BT601), 0.01f);
        assertArrayEquals(new float[] { 255, 255, 255 }, converted(235, 128, 128, BT601), 0.01f);
    }

    @Test
    public void aFileThatDoesNotSayIsBt709AboveStandardDefinitionAndLimitedRange() {
        Letterbox.Matrix hd = Letterbox.Matrix.of(0, null, 1920, 1080);
        assertEquals(Letterbox.Matrix.BT709, hd.standard);
        assertEquals(false, hd.fullRange);
        assertEquals(Letterbox.Matrix.BT709, Letterbox.Matrix.of(0, null, 720, 1280).standard);
        assertEquals(Letterbox.Matrix.BT601, Letterbox.Matrix.of(0, null, 720, 576).standard);
        assertEquals(Letterbox.Matrix.BT601, Letterbox.Matrix.of(0, null, 640, 480).standard);
        Letterbox.Matrix said = Letterbox.Matrix.of(Letterbox.Matrix.BT601, true, 1920, 1080);
        assertEquals(Letterbox.Matrix.BT601, said.standard);
        assertEquals(true, said.fullRange);
    }

    @Test
    public void sixteenBitSamplesAreReadByTheirHighByte() {
        // Two bytes per sample, little-endian: the high byte holds the 8-bit value.
        byte[] y = { 0, (byte) 200, 0, (byte) 200, 0, (byte) 200, 0, (byte) 200 };
        byte[] u = { 0, (byte) 128 };
        byte[] v = { 0, (byte) 128 };
        Letterbox.Yuv deep = new Letterbox.Yuv(2, 2, y, 4, 2, u, v, 2, 2, 1, 0, BT601);
        float[] out = new float[3 * 2 * 2];
        Letterbox.fill(deep, 2, 2, false, out);
        assertEquals(shade(200), out[0], 0.01f);
    }
}
