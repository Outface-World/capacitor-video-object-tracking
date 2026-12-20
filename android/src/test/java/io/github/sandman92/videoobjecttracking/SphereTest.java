package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Directions, views and boxes on the sphere: the cases of {@code sphere.json}, which the iOS tests run too, and the views' turns. */
public class SphereTest {

    private static final double DEG = 1e-3;
    private static final double FRACTION = 1e-5;

    private static double[] vector(JSONArray values) throws Exception {
        return new double[] { values.getDouble(0), values.getDouble(1), values.getDouble(2) };
    }

    @Test
    public void directionsHaveTheirYawAndPitch() throws Exception {
        JSONArray cases = Vectors.read("sphere.json").getJSONArray("directions");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            double[] d = vector(c.getJSONArray("direction"));
            assertEquals(name, 0, Sphere.angle(d, Sphere.direction(c.getDouble("yaw"), c.getDouble("pitch"))), DEG);
            double yaw = Sphere.yaw(d);
            // 180 and -180 are one yaw.
            assertEquals(name, 0, Math.IEEEremainder(yaw - c.getDouble("yaw"), 360), DEG);
            assertEquals(name, c.getDouble("pitch"), Sphere.pitch(d), DEG);
        }
    }

    @Test
    public void framePositionsHaveTheirDirection() throws Exception {
        JSONArray cases = Vectors.read("sphere.json").getJSONArray("frame");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            double[] d = Sphere.atFrame(c.getDouble("x"), c.getDouble("y"));
            assertEquals(c.getString("name"), 0, Sphere.angle(d, Sphere.direction(c.getDouble("yaw"), c.getDouble("pitch"))), DEG);
        }
    }

    @Test
    public void aBoxOfTheFrameCoversItsPartOfTheSphere() throws Exception {
        JSONArray cases = Vectors.read("sphere.json").getJSONArray("regions");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            JSONObject box = c.getJSONObject("box");
            Sphere.Region region = Sphere.region(box.getDouble("x"), box.getDouble("y"), box.getDouble("width"), box.getDouble("height"));
            String name = c.getString("name");
            assertEquals(name, 0, Sphere.angle(region.centre, Sphere.direction(c.getDouble("yaw"), c.getDouble("pitch"))), DEG);
            assertEquals(name, c.getDouble("sizeDeg"), region.sizeDeg, DEG);
        }
    }

    @Test
    public void aBoxOfAViewIsCarriedToTheFrame() throws Exception {
        JSONArray cases = Vectors.read("sphere.json").getJSONArray("views");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String name = c.getString("name");
            JSONObject v = c.getJSONObject("view");
            Sphere.View view = Sphere.View.look(
                v.getDouble("yaw"),
                v.getDouble("pitch"),
                v.getInt("width"),
                v.getInt("height"),
                v.getDouble("fieldOfView")
            );
            JSONObject b = c.getJSONObject("box");
            double cx = b.getDouble("centreX");
            double cy = b.getDouble("centreY");
            double w = b.getDouble("width");
            double h = b.getDouble("height");
            double[] got = Sphere.frameBox(view, cx, cy, w, h);
            JSONObject want = c.getJSONObject("frameBox");
            assertEquals(name, want.getDouble("x"), got[0], FRACTION);
            assertEquals(name, want.getDouble("y"), got[1], FRACTION);
            assertEquals(name, want.getDouble("width"), got[2], FRACTION);
            assertEquals(name, want.getDouble("height"), got[3], FRACTION);
            double fov = Sphere.boxFieldOfView(view.ray(cx, cy), view, cx, cy, w, h);
            assertEquals(name, c.getDouble("fieldOfView"), fov, DEG);
        }
    }

    @Test
    public void aViewStraightOverheadOrUnderfootHasItsTopAlongItsYaw() {
        // Looking straight overhead the top edge points to yaw + 180°; straight underfoot, to the yaw.
        Sphere.View top = Sphere.View.look(0, 90, 101, 101, 90);
        assertEquals(180, Math.abs(Sphere.yaw(top.ray(50, 0))), DEG);
        Sphere.View bottom = Sphere.View.look(0, -90, 101, 101, 90);
        assertEquals(0, Sphere.yaw(bottom.ray(50, 0)), DEG);
        Sphere.View turned = Sphere.View.look(30, 90, 101, 101, 90);
        assertEquals(-150, Sphere.yaw(turned.ray(50, 0)), DEG);
    }

    @Test
    public void aViewTurnsUprightOrTheShortestWay() {
        Sphere.View view = Sphere.View.look(0, 0, 100, 100, 90);
        double[] target = Sphere.direction(40, 10);
        Sphere.View upright = view.uprightAt(target);
        assertEquals(0, Sphere.angle(upright.forward, target), DEG);
        assertEquals("upright: its right is level", 0, upright.right[1], 1e-9);
        assertEquals("the same width of view", view.focal, upright.focal, 0);

        Sphere.View tilted = Sphere.View.look(0, 80, 100, 100, 90);
        Sphere.View over = tilted.turnedTo(Sphere.direction(180, 80));
        assertEquals(0, Sphere.angle(over.forward, Sphere.direction(180, 80)), DEG);
        // Over the pole the shortest way keeps the view's right as it was, so the subject does not spin.
        assertEquals(0, Sphere.angle(over.right, tilted.right), DEG);
    }

    @Test
    public void aViewProjectsWhatItRaysAndNothingBehindIt() {
        Sphere.View view = Sphere.View.look(-70, 25, 160, 120, 100);
        double[] at = new double[2];
        for (double[] p : new double[][] {
            { 0, 0 },
            { 159, 119 },
            { 80.25, 12.5 }
        }) {
            assertTrue(view.project(view.ray(p[0], p[1]), at));
            assertEquals(p[0], at[0], 1e-9);
            assertEquals(p[1], at[1], 1e-9);
        }
        double[] behind = { -view.forward[0], -view.forward[1], -view.forward[2] };
        assertTrue(!view.project(behind, at));
    }

    @Test
    public void aViewDrawnBehindTakesTheRightEdgeOnItsLeftAndTheLeftEdgeOnItsRight() {
        int w = 64;
        int h = 32;
        byte[] data = new byte[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) data[y * w + x] = (byte) (x < w / 2 ? 20 : 220);
        LumaFrame frame = new LumaFrame(w, h, data, 0);
        LumaFrame view = Sphere.View.look(180, 0, 40, 40, 60).render(frame);
        assertEquals(220, view.data[20 * 40 + 5] & 0xff, 1);
        assertEquals(20, view.data[20 * 40 + 34] & 0xff, 1);
    }

    @Test
    public void theBoxInAViewStandsForTheRegionsMiddleAndSpread() {
        // A box of the frame seen straight on: its box in the view has the same middle.
        Sphere.Region region = Sphere.region(0.45, 0.45, 0.1, 0.1);
        Sphere.View view = Sphere.View.look(region.centre, 200, 200, 90);
        float[] box = Sphere.viewBox(view, region);
        assertEquals(view.centreX(), box[0] + box[2] / 2, 0.5);
        assertEquals(view.centreY(), box[1] + box[3] / 2, 0.5);
        // And reaching behind the view's side, none.
        Sphere.View aside = Sphere.View.look(90, 0, 200, 200, 90);
        assertEquals(null, Sphere.viewBox(aside, region));
    }
}
