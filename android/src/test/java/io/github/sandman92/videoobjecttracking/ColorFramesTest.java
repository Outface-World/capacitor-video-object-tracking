package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.MediaFormat;
import org.junit.Test;

/** Which colour standard and range a decoded frame is converted with. */
public class ColorFramesTest {

    private static final ColorFrames.Tags NONE = new ColorFrames.Tags(null, null);

    private static ColorFrames.Tags tags(Integer standard, Integer range) {
        return new ColorFrames.Tags(standard, range);
    }

    @Test
    public void eachStandardMapsToItsMatrix() {
        assertEquals(Letterbox.Matrix.BT709, ColorFrames.standard(MediaFormat.COLOR_STANDARD_BT709));
        assertEquals(Letterbox.Matrix.BT601, ColorFrames.standard(MediaFormat.COLOR_STANDARD_BT601_PAL));
        assertEquals(Letterbox.Matrix.BT601, ColorFrames.standard(MediaFormat.COLOR_STANDARD_BT601_NTSC));
        assertEquals(Letterbox.Matrix.BT2020, ColorFrames.standard(MediaFormat.COLOR_STANDARD_BT2020));
        assertEquals(0, ColorFrames.standard(0));
        assertEquals(0, ColorFrames.standard(99));
    }

    @Test
    public void eachRangeMapsToFullOrLimited() {
        assertTrue(ColorFrames.full(MediaFormat.COLOR_RANGE_FULL));
        assertFalse(ColorFrames.full(MediaFormat.COLOR_RANGE_LIMITED));
        assertNull(ColorFrames.full(0));
    }

    @Test
    public void theDecodersOutputWinsOverTheFile() {
        Letterbox.Matrix m = ColorFrames.matrix(
            tags(MediaFormat.COLOR_STANDARD_BT2020, MediaFormat.COLOR_RANGE_FULL),
            tags(MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_RANGE_LIMITED),
            1920,
            1080
        );
        assertEquals(Letterbox.Matrix.BT2020, m.standard);
        assertTrue(m.fullRange);
    }

    @Test
    public void theFileIsReadWhereTheOutputSaysNothing() {
        Letterbox.Matrix m = ColorFrames.matrix(
            NONE,
            tags(MediaFormat.COLOR_STANDARD_BT601_NTSC, MediaFormat.COLOR_RANGE_FULL),
            1920,
            1080
        );
        assertEquals(Letterbox.Matrix.BT601, m.standard);
        assertTrue(m.fullRange);
    }

    @Test
    public void aTagTheOutputDoesNotKnowFallsThroughToTheFile() {
        Letterbox.Matrix m = ColorFrames.matrix(
            tags(99, 0),
            tags(MediaFormat.COLOR_STANDARD_BT709, MediaFormat.COLOR_RANGE_FULL),
            640,
            480
        );
        assertEquals(Letterbox.Matrix.BT709, m.standard);
        assertTrue(m.fullRange);
    }

    @Test
    public void theStandardAndTheRangeAreTakenEachFromWhereverItIsNamed() {
        Letterbox.Matrix m = ColorFrames.matrix(
            tags(null, MediaFormat.COLOR_RANGE_FULL),
            tags(MediaFormat.COLOR_STANDARD_BT2020, MediaFormat.COLOR_RANGE_LIMITED),
            1920,
            1080
        );
        assertEquals(Letterbox.Matrix.BT2020, m.standard);
        assertTrue(m.fullRange);
    }

    @Test
    public void untaggedVideoIsGuessedFromItsSizeInLimitedRange() {
        Letterbox.Matrix hd = ColorFrames.matrix(NONE, NONE, 1920, 1080);
        assertEquals(Letterbox.Matrix.BT709, hd.standard);
        assertFalse(hd.fullRange);
        Letterbox.Matrix sd = ColorFrames.matrix(NONE, tags(0, 0), 720, 576);
        assertEquals(Letterbox.Matrix.BT601, sd.standard);
        assertFalse(sd.fullRange);
    }
}
