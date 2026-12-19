package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Tracks over the sphere of a generated equirectangular scene ({@link SphereScene}): a box and
 * points followed across the left and right edges, along 60° above and below the horizon, and over
 * the points straight overhead and underfoot, forwards and backwards from the start frame.
 */
public class SphereTrackTest {

    /** Every row's direction is within this of the card's, degrees. */
    static final double DIRECTION_BOUND = 3;
    /** A row's field of view is at most this many times the card's size. */
    static final double FOV_BOUND = 2;
    /**
     * How far outside a row's field of view a corner of the card may lie, degrees: the field of
     * view has no margin, and the tracker carries the start box at its size as the card turns in the view.
     */
    static final double HOLD_SLACK = 1;
    /**
     * How far outside a row's box of the frame a corner of the card may lie on the path near the
     * point overhead, degrees: the box keeps its drawn shape while the view is upright, and the card
     * leans in an upright view away from its middle, most near the poles.
     */
    static final double NEAR_POLE_BOX_SLACK = 4.5;
    static final int WIDTH = 1280;
    static final int HEIGHT = 640;
    static final int FRAMES = 91;

    private static float[] floats(double[] values) {
        float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) out[i] = (float) values[i];
        return out;
    }

    /** The rows of a box track from {@code seed}, a box drawn close round the card there. */
    private static List<TrackRow> boxRows(SphereScene scene, int seed) throws Exception {
        TrackRun run = new TrackRun(
            scene::reader,
            floats(scene.box(seed)),
            true,
            true,
            scene.timeUs(seed),
            0,
            Long.MAX_VALUE,
            TrackRun.BUFFER_BYTES
        );
        List<TrackRow> rows = run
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
        assertEquals("one row a frame, both ways from the start frame", FRAMES, rows.size());
        return rows;
    }

    private static void checkBoxTrack(SphereScene.Path path, int seed) throws Exception {
        checkBoxTrack(path, seed, -1);
    }

    /** The same, and with {@code boxSlack} 0 or more, the row's box of the frame holds the card to within that many degrees. */
    private static void checkBoxTrack(SphereScene.Path path, int seed, double boxSlack) throws Exception {
        SphereScene scene = new SphereScene(path, WIDTH, HEIGHT, FRAMES);
        double worst = 0;
        double widest = 0;
        double farthest = Double.NEGATIVE_INFINITY;
        for (TrackRow row : boxRows(scene, seed)) {
            String at = path + " from frame " + seed + ", at " + row.timeUs + " us";
            assertTrue("lost: " + at, row.anyTracked());
            int frame = (int) Math.round((row.timeUs * SphereScene.FPS) / 1e6);
            double[] truth = scene.centre(frame);
            double[] found = Sphere.direction(row.sphere[0], row.sphere[1]);
            double off = Sphere.angle(truth, found);
            worst = Math.max(worst, off);
            assertTrue("direction " + off + "° off: " + at, off <= DIRECTION_BOUND);
            // The field of view holds every corner of the card, and is at most twice its size.
            for (double[] corner : scene.corners(frame)) {
                double outside = Sphere.angle(found, corner) - row.sphere[2] / 2;
                farthest = Math.max(farthest, outside);
                assertTrue("a corner " + outside + "° outside the field of view: " + at, outside <= HOLD_SLACK);
            }
            if (boxSlack >= 0) {
                for (double[] corner : scene.corners(frame)) {
                    assertTrue("a corner outside the row's box: " + at, inside(row.values, corner, boxSlack));
                }
            }
            widest = Math.max(widest, row.sphere[2] / scene.sizeDeg());
            assertTrue("field of view " + row.sphere[2] + "°: " + at, row.sphere[2] <= FOV_BOUND * scene.sizeDeg());
        }
        System.out.println(
            path +
                " box from " +
                seed +
                ": worst " +
                worst +
                "°, widest " +
                widest +
                " × the card, a corner at most " +
                farthest +
                "° outside"
        );
    }

    /** Whether {@code d} lies in {@code box} of the frame, {@code x + width} perhaps past 1, to within {@code slackDeg}. */
    private static boolean inside(float[] box, double[] d, double slackDeg) {
        double pitch = Sphere.pitch(d);
        double top = 90 - 180 * box[1];
        double bottom = 90 - 180 * (box[1] + box[3]);
        if (pitch > top + slackDeg || pitch < bottom - slackDeg) return false;
        double x = (Sphere.yaw(d) + 180) / 360;
        double from = x - box[0];
        from -= Math.floor(from);
        double slack = slackDeg / 360 / Math.max(1e-6, Math.cos(pitch * Sphere.RAD));
        return from <= box[2] + slack || from >= 1 - slack;
    }

    @Test
    public void aBoxIsFollowedAcrossTheLeftAndRightEdges() throws Exception {
        checkBoxTrack(SphereScene.Path.EDGE, 0);
        checkBoxTrack(SphereScene.Path.EDGE, FRAMES - 1);
    }

    @Test
    public void aBoxIsFollowedAlong60DegreesAboveAndBelow() throws Exception {
        checkBoxTrack(SphereScene.Path.ABOVE, 0);
        checkBoxTrack(SphereScene.Path.ABOVE, FRAMES - 1);
        checkBoxTrack(SphereScene.Path.BELOW, 0);
        checkBoxTrack(SphereScene.Path.BELOW, FRAMES - 1);
    }

    @Test
    public void aBoxIsFollowedOverThePointStraightOverhead() throws Exception {
        checkBoxTrack(SphereScene.Path.OVERHEAD, 0);
        checkBoxTrack(SphereScene.Path.OVERHEAD, FRAMES - 1);
    }

    @Test
    public void aBoxIsFollowedUnderThePointStraightUnderfoot() throws Exception {
        checkBoxTrack(SphereScene.Path.UNDERFOOT, 0);
        checkBoxTrack(SphereScene.Path.UNDERFOOT, FRAMES - 1);
    }

    @Test
    public void aTallBoxTurnsWithTheViewOnAPathThatPassesNearThePointOverhead() throws Exception {
        // Where the view turns the shortest way the card turns in it, and the box with it.
        checkBoxTrack(SphereScene.Path.NEAR_POLE, 0, NEAR_POLE_BOX_SLACK);
        checkBoxTrack(SphereScene.Path.NEAR_POLE, FRAMES - 1, NEAR_POLE_BOX_SLACK);
    }

    @Test
    public void aBoxOverThePoleStartsATrack() throws Exception {
        // The middle frame's box is as wide as the frame and reaches the top.
        checkBoxTrack(SphereScene.Path.OVERHEAD, FRAMES / 2);
        checkBoxTrack(SphereScene.Path.UNDERFOOT, FRAMES / 2);
        checkBoxTrack(SphereScene.Path.EDGE, FRAMES / 2);
    }

    /** Three points on the card, half-way from its centre to three of its corners, as directions. */
    private static double[][] pointDirections(SphereScene scene, int frame) {
        double[][] corners = scene.corners(frame);
        double[] c = scene.centre(frame);
        double[][] picks = { corners[0], corners[3], corners[1] };
        double[][] out = new double[3][];
        for (int i = 0; i < 3; i++) {
            out[i] = Sphere.unit(new double[] {
                c[0] + 0.5 * (picks[i][0] - c[0]),
                c[1] + 0.5 * (picks[i][1] - c[1]),
                c[2] + 0.5 * (picks[i][2] - c[2])
            });
        }
        return out;
    }

    /** {@link #pointDirections} as fractions of the equirectangular frame. */
    private static float[] points(SphereScene scene, int frame) {
        double[][] directions = pointDirections(scene, frame);
        float[] out = new float[6];
        for (int i = 0; i < 3; i++) {
            double x = (Sphere.yaw(directions[i]) + 180) / 360;
            out[2 * i] = (float) (x - Math.floor(x));
            out[2 * i + 1] = (float) ((90 - Sphere.pitch(directions[i])) / 180);
        }
        return out;
    }

    @Test
    public void pointsAreFollowedOverThePointStraightOverheadAndAcrossTheEdges() throws Exception {
        for (SphereScene.Path path : new SphereScene.Path[] { SphereScene.Path.OVERHEAD, SphereScene.Path.EDGE }) {
            SphereScene scene = new SphereScene(path, WIDTH, HEIGHT, FRAMES);
            TrackRun run = new TrackRun(scene::reader, points(scene, 0), false, true, 0, 0, Long.MAX_VALUE, TrackRun.BUFFER_BYTES);
            List<TrackRow> rows = run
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
            assertEquals(FRAMES, rows.size());
            double worst = 0;
            for (TrackRow row : rows) {
                assertTrue(path + ": a point lost at " + row.timeUs, row.tracked[0] && row.tracked[1] && row.tracked[2]);
                int frame = (int) Math.round((row.timeUs * SphereScene.FPS) / 1e6);
                double[][] truth = pointDirections(scene, frame);
                double[] middle = Sphere.unit(new double[] {
                    truth[0][0] + truth[1][0] + truth[2][0],
                    truth[0][1] + truth[1][1] + truth[2][1],
                    truth[0][2] + truth[1][2] + truth[2][2]
                });
                double[] found = Sphere.direction(row.sphere[0], row.sphere[1]);
                double off = Sphere.angle(middle, found);
                worst = Math.max(worst, off);
                assertTrue(path + ": the points' middle " + off + "° off at " + row.timeUs, off <= DIRECTION_BOUND);
                // The field of view is the smallest circle round the middle that holds the points.
                double widest = 0;
                for (int i = 0; i < 3; i++) {
                    double[] d = Sphere.direction(360 * row.values[2 * i] - 180, 90 - 180 * row.values[2 * i + 1]);
                    widest = Math.max(widest, Sphere.angle(found, d));
                }
                assertEquals(2 * widest, row.sphere[2], 0.01);
            }
            System.out.println(path + " points: worst " + worst + "°");
        }
    }

    @Test
    public void rowsCarryTheDirectionAndALostRowNone() throws Exception {
        SphereScene scene = new SphereScene(SphereScene.Path.EDGE, WIDTH, HEIGHT, FRAMES);
        JSONArray rows = new JSONObject(
            new TrackRun(scene::reader, floats(scene.box(0)), true, true, 0, 0, Long.MAX_VALUE, TrackRun.BUFFER_BYTES)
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
                .toJson()
        ).getJSONArray("rows");
        JSONObject first = rows.getJSONObject(0);
        assertNotNull(first.opt("yaw"));
        assertNotNull(first.opt("pitch"));
        assertNotNull(first.opt("fieldOfView"));
        JSONObject box = first.getJSONObject("box");
        assertTrue(box.getDouble("x") >= 0 && box.getDouble("x") < 1);
        JSONObject middle = rows.getJSONObject(FRAMES / 2);
        JSONObject across = middle.getJSONObject("box");
        assertTrue("the box across the edges runs past 1", across.getDouble("x") + across.getDouble("width") > 1);

        TrackRow lost = TrackRow.sphere(0, true, new float[4], new boolean[] { false }, 0, null);
        StringBuilder json = new StringBuilder();
        lost.appendJson(json);
        JSONObject parsed = new JSONObject(json.toString());
        assertEquals("lost", parsed.getString("state"));
        assertNull(parsed.opt("yaw"));
        assertNull(parsed.opt("fieldOfView"));
    }
}
