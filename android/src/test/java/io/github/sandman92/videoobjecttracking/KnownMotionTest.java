package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/**
 * The tracker's bound on the generated scene: a textured square moving at known positions over a
 * moving background, landscape and upright. The centre of every tracked box, and every tracked
 * point, is within 2 % of the frame's width of where the scene put it.
 */
public class KnownMotionTest {

    private static final double BOUND = 0.02;

    /** The scene's frames as a decoder would hand them over. */
    private static FrameReader reader(KnownMotion scene) {
        return new FrameReader() {
            @Override
            public long durationUs() {
                return scene.timeUs(scene.frames - 1) + 1;
            }

            @Override
            public int width() {
                return scene.width;
            }

            @Override
            public int height() {
                return scene.height;
            }

            @Override
            public void decode(long fromUs, long toUs, long minGapUs, Sink sink) throws InterruptedException {
                long last = Long.MIN_VALUE;
                for (int f = 0; f < scene.frames; f++) {
                    long time = scene.timeUs(f);
                    if (time < fromUs) continue;
                    if (time > toUs) return;
                    if (last != Long.MIN_VALUE && time - last < minGapUs) continue;
                    last = time;
                    if (!sink.frame(new LumaFrame(scene.width, scene.height, scene.luma(f), time))) return;
                }
            }

            @Override
            public void close() {}
        };
    }

    private static final TrackRun.Listener RUN = new TrackRun.Listener() {
        @Override
        public boolean stopped() {
            return false;
        }

        @Override
        public void progress(double done) {}
    };

    private static List<TrackRow> track(KnownMotion scene, float[] coords, boolean isBox, int startFrame) throws Exception {
        return new TrackRun(() -> reader(scene), coords, isBox, scene.timeUs(startFrame), 0, Long.MAX_VALUE, TrackRun.BUFFER_BYTES)
            .run(RUN)
            .rows();
    }

    private static void boxStaysOnTheSquare(KnownMotion scene) throws Exception {
        int start = scene.frames / 3;
        float w = (float) scene.side / scene.width;
        float h = (float) scene.side / scene.height;
        float[] box = { (float) scene.centreX(start) - w / 2, (float) scene.centreY(start) - h / 2, w, h };
        List<TrackRow> rows = track(scene, box, true, start);
        assertEquals("one row per frame, both ways from the start frame", scene.frames, rows.size());
        for (TrackRow row : rows) {
            assertTrue("followed to both ends of the range", row.anyTracked());
            int frame = scene.frameAt(row.timeUs);
            double cx = row.values[0] + row.values[2] / 2;
            double cy = row.values[1] + row.values[3] / 2;
            assertEquals("centre x on frame " + frame, scene.centreX(frame), cx, BOUND);
            assertEquals("centre y on frame " + frame, scene.centreY(frame), cy, (BOUND * scene.width) / scene.height);
            assertTrue(row.confidence >= 0 && row.confidence <= 1);
        }
    }

    private static void pointsStayOnTheSquare(KnownMotion scene) throws Exception {
        int start = scene.frames / 3;
        // Three points on the square, as offsets from its centre in pixels.
        float q = scene.side / 4f;
        float[][] offsets = {
            { -q, -q },
            { q, 0 },
            { 0, q }
        };
        float[] coords = new float[6];
        for (int i = 0; i < 3; i++) {
            coords[2 * i] = (float) scene.centreX(start) + offsets[i][0] / scene.width;
            coords[2 * i + 1] = (float) scene.centreY(start) + offsets[i][1] / scene.height;
        }
        List<TrackRow> rows = track(scene, coords, false, start);
        assertEquals(scene.frames, rows.size());
        for (TrackRow row : rows) {
            int frame = scene.frameAt(row.timeUs);
            for (int i = 0; i < 3; i++) {
                assertTrue("point " + i + " on frame " + frame, row.tracked[i]);
                assertEquals(
                    "point " + i + " x on frame " + frame,
                    scene.centreX(frame) + offsets[i][0] / scene.width,
                    row.values[2 * i],
                    BOUND
                );
                assertEquals(
                    "point " + i + " y on frame " + frame,
                    scene.centreY(frame) + offsets[i][1] / scene.height,
                    row.values[2 * i + 1],
                    (BOUND * scene.width) / scene.height
                );
            }
        }
    }

    @Test
    public void aBoxOnALandscapeScene() throws Exception {
        boxStaysOnTheSquare(new KnownMotion(320, 180, 90, 30));
    }

    @Test
    public void aBoxOnAnUprightScene() throws Exception {
        boxStaysOnTheSquare(new KnownMotion(180, 320, 90, 30));
    }

    @Test
    public void threePointsOnALandscapeScene() throws Exception {
        pointsStayOnTheSquare(new KnownMotion(320, 180, 90, 30));
    }

    @Test
    public void threePointsOnAnUprightScene() throws Exception {
        pointsStayOnTheSquare(new KnownMotion(180, 320, 90, 30));
    }
}
