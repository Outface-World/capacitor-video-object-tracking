package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

/**
 * {@code detect()} on an equirectangular frame, with a model that sees cards where they are: each
 * view reports a card's box where it falls in it, cut by the view's edges, so a card across the
 * edges or over a pole is seen in more than one view. The on-device tests run the real model on
 * the clips.
 */
public class SphereDetectTest {

    static final int INPUT = 416;
    static final double DIRECTION_BOUND = 3;

    /**
     * A card the model sees: its corners, its label and how sure the model is of all of it, and
     * the label and confidence views pointed above the horizon give it, as a model may name one
     * subject differently seen from another angle.
     */
    private static final class Card {

        final double[][] corners;
        final String label;
        final float confidence;
        final String labelFromAbove;
        final float confidenceFromAbove;

        Card(double[][] corners, String label, float confidence) {
            this(corners, label, confidence, label, confidence);
        }

        Card(double[][] corners, String label, float confidence, String labelFromAbove, float confidenceFromAbove) {
            this.corners = corners;
            this.label = label;
            this.confidence = confidence;
            this.labelFromAbove = labelFromAbove;
            this.confidenceFromAbove = confidenceFromAbove;
        }
    }

    /** Sees each card whose corners are all ahead of the view and at least a third of whose box is in it. */
    private static SphereDetect.Model seeing(Card... cards) {
        return (view) -> {
            List<YoloxDecoder.Detection> out = new ArrayList<>();
            double[] at = new double[2];
            for (Card card : cards) {
                double left = Double.POSITIVE_INFINITY;
                double top = Double.POSITIVE_INFINITY;
                double right = Double.NEGATIVE_INFINITY;
                double bottom = Double.NEGATIVE_INFINITY;
                boolean ahead = true;
                for (double[] corner : card.corners) {
                    if (!view.project(corner, at)) {
                        ahead = false;
                        break;
                    }
                    // Pixel centres to the edges the model's boxes count from.
                    left = Math.min(left, at[0] + 0.5);
                    right = Math.max(right, at[0] + 0.5);
                    top = Math.min(top, at[1] + 0.5);
                    bottom = Math.max(bottom, at[1] + 0.5);
                }
                if (!ahead) continue;
                double area = (right - left) * (bottom - top);
                double l = Math.max(0, left);
                double t = Math.max(0, top);
                double r = Math.min(view.width, right);
                double b = Math.min(view.height, bottom);
                if (r <= l || b <= t) continue;
                double shown = ((r - l) * (b - t)) / area;
                if (shown < 1 / 3.0) continue;
                boolean above = view.forward[1] > 0.1;
                out.add(
                    new YoloxDecoder.Detection(
                        above ? card.labelFromAbove : card.label,
                        (float) ((above ? card.confidenceFromAbove : card.confidence) * shown),
                        (float) (l / view.width),
                        (float) (t / view.height),
                        (float) ((r - l) / view.width),
                        (float) ((b - t) / view.height)
                    )
                );
            }
            return out;
        };
    }

    private static List<SphereDetect.Found> detect(int maxResults, Card... cards) throws Exception {
        return SphereDetect.detect(SphereDetect.views(INPUT, INPUT), seeing(cards), maxResults);
    }

    private static void checkFoundOnce(SphereScene.Path path, int frame) throws Exception {
        SphereScene scene = new SphereScene(path, 64, 32, 91);
        String at = path + " frame " + frame;
        List<SphereDetect.Found> found = detect(100, new Card(scene.corners(frame), "chair", 0.9f));
        assertEquals("once: " + at, 1, found.size());
        SphereDetect.Found f = found.get(0);
        double off = Sphere.angle(f.centre, scene.centre(frame));
        assertTrue(at + ": " + off + "° off", off <= DIRECTION_BOUND);
        for (double[] corner : scene.corners(frame)) {
            assertTrue(at + ": a corner outside the field of view", Sphere.angle(f.centre, corner) <= f.fieldOfView / 2 + 1e-4);
        }
        assertTrue(f.box[0] >= 0 && f.box[0] < 1);
        System.out.println(at + ": " + off + "° off, box " + java.util.Arrays.toString(f.box));
    }

    @Test
    public void aSubjectIsFoundOnceWhereverItIs() throws Exception {
        checkFoundOnce(SphereScene.Path.EDGE, 0);
        checkFoundOnce(SphereScene.Path.ABOVE, 45);
        checkFoundOnce(SphereScene.Path.BELOW, 45);
        checkFoundOnce(SphereScene.Path.OVERHEAD, 0);
        checkFoundOnce(SphereScene.Path.OVERHEAD, 20);
        checkFoundOnce(SphereScene.Path.UNDERFOOT, 70);
    }

    @Test
    public void aSubjectAcrossTheEdgesHasABoxRunningPastTheRightEdge() throws Exception {
        checkFoundOnce(SphereScene.Path.EDGE, 45);
        SphereScene scene = new SphereScene(SphereScene.Path.EDGE, 64, 32, 91);
        double[] box = detect(100, new Card(scene.corners(45), "chair", 0.9f)).get(0).box;
        assertTrue(box[0] < 1 && box[0] + box[2] > 1);
    }

    @Test
    public void aSubjectOverAPoleHasABoxAsWideAsTheFrame() throws Exception {
        checkFoundOnce(SphereScene.Path.OVERHEAD, 45);
        checkFoundOnce(SphereScene.Path.UNDERFOOT, 45);
        SphereScene over = new SphereScene(SphereScene.Path.OVERHEAD, 64, 32, 91);
        double[] top = detect(100, new Card(over.corners(45), "chair", 0.9f)).get(0).box;
        assertEquals(0, top[0], 0);
        assertEquals(1, top[2], 0);
        assertEquals(0, top[1], 0);
        SphereScene under = new SphereScene(SphereScene.Path.UNDERFOOT, 64, 32, 91);
        double[] bottom = detect(100, new Card(under.corners(45), "chair", 0.9f)).get(0).box;
        assertEquals(1, bottom[2], 0);
        assertEquals(1, bottom[1] + bottom[3], 1e-9);
    }

    /** A card 20° high, its centre at {@code yaw}, {@code pitch}, upright. */
    private static Card card(double yaw, double pitch, String label, float confidence) {
        double[] c = Sphere.direction(yaw, pitch);
        double[] up = Sphere.direction(yaw, pitch + 90);
        double[] right = Sphere.cross(up, c);
        double h = Math.tan(10 * Sphere.RAD);
        double[][] corners = new double[4][];
        int i = 0;
        for (int s = -1; s <= 1; s += 2) {
            for (int t = -1; t <= 1; t += 2) {
                corners[i++] = Sphere.unit(new double[] {
                    c[0] + s * h * right[0] + t * h * up[0],
                    c[1] + s * h * right[1] + t * h * up[1],
                    c[2] + s * h * right[2] + t * h * up[2]
                });
            }
        }
        return new Card(corners, label, confidence);
    }

    @Test
    public void subjectsApartAreEachFoundTheMostConfidentFirstAndCapped() throws Exception {
        List<SphereDetect.Found> found = detect(
            100,
            card(10, 0, "chair", 0.6f),
            card(-100, 30, "dog", 0.8f),
            card(170, -50, "chair", 0.7f)
        );
        assertEquals(3, found.size());
        assertEquals("dog", found.get(0).label);
        assertEquals("chair", found.get(1).label);
        assertEquals(0.7f, found.get(1).confidence, 1e-6);
        List<SphereDetect.Found> capped = detect(1, card(10, 0, "chair", 0.6f), card(-100, 30, "dog", 0.8f));
        assertEquals(1, capped.size());
        assertEquals("dog", capped.get(0).label);
    }

    @Test
    public void boxesOverlappingAlmostWhollyAreOneSubjectWhateverTheirLabels() throws Exception {
        assertEquals(1, detect(100, card(5, 0, "chair", 0.9f), card(5.5, 0, "couch", 0.5f)).size());
        // Overlapping by half, with labels that differ, two.
        assertEquals(2, detect(100, card(5, 0, "chair", 0.9f), card(15, 0, "dog", 0.5f)).size());
    }

    @Test
    public void aSubjectNamedDifferentlyByTwoViewsIsFoundOnceByItsSurerName() throws Exception {
        // At 45° above, the view at the horizon and the view at 60° above both see all of it.
        for (double yaw : new double[] { 0, 30, 180 }) {
            List<SphereDetect.Found> found = detect(100, card(yaw, 45, "chair", 0.6f, "bench", 0.8f));
            assertEquals("once at yaw " + yaw, 1, found.size());
            assertEquals("bench", found.get(0).label);
            assertEquals(0.8f, found.get(0).confidence, 1e-6);
        }
        for (SphereScene.Path path : SphereScene.Path.values()) {
            SphereScene scene = new SphereScene(path, 64, 32, 91);
            for (int frame : new int[] { 0, 20, 45, 70, 90 }) {
                List<SphereDetect.Found> found = detect(100, new Card(scene.corners(frame), "chair", 0.6f, "bench", 0.8f));
                assertEquals("once: " + path + " frame " + frame, 1, found.size());
            }
        }
    }

    /** {@link #card(double, double, String, float)}, named {@code labelFromAbove} by views above the horizon. */
    private static Card card(double yaw, double pitch, String label, float confidence, String labelFromAbove, float confidenceFromAbove) {
        Card plain = card(yaw, pitch, label, confidence);
        return new Card(plain.corners, label, confidence, labelFromAbove, confidenceFromAbove);
    }

    @Test
    public void aBoxWhoseLeftEdgeRoundsToTheRightEdgeStartsAtTheLeft() throws Exception {
        double[] c = Sphere.direction(0, 0);
        SphereDetect.Found f = new SphereDetect.Found(
            "chair",
            0.5f,
            0,
            true,
            0,
            c,
            new double[][] { c },
            new double[] { 0.999999, 0.4, 0.1, 0.2 },
            30
        );
        JSONObject box = f.json().getJSONObject("box");
        assertEquals(0, box.getDouble("x"), 0);
        assertEquals(0.1, box.getDouble("width"), 1e-9);
        JSONObject json = f.json();
        assertEquals(0, json.getDouble("yaw"), 0);
        assertEquals(30, json.getDouble("fieldOfView"), 0);
    }
}
