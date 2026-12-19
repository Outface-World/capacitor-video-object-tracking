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
        /** The views, by index, that see the card at all; null for every view. */
        final int[] seenBy;
        /** The views, by index, that name it {@code labelFromAbove} instead of by their pitch; null for none. */
        final int[] namedBy;

        Card(double[][] corners, String label, float confidence) {
            this(corners, label, confidence, label, confidence);
        }

        Card(double[][] corners, String label, float confidence, String labelFromAbove, float confidenceFromAbove) {
            this(corners, label, confidence, labelFromAbove, confidenceFromAbove, null, null);
        }

        Card(
            double[][] corners,
            String label,
            float confidence,
            String labelFromAbove,
            float confidenceFromAbove,
            int[] seenBy,
            int[] namedBy
        ) {
            this.corners = corners;
            this.label = label;
            this.confidence = confidence;
            this.labelFromAbove = labelFromAbove;
            this.confidenceFromAbove = confidenceFromAbove;
            this.seenBy = seenBy;
            this.namedBy = namedBy;
        }

        /** The same card seen only by the views {@code seenBy}. */
        Card seenOnlyBy(int... seenBy) {
            return new Card(corners, label, confidence, labelFromAbove, confidenceFromAbove, seenBy, namedBy);
        }

        /** The same card, named {@code other} with {@code otherConfidence} by the views {@code namedBy} and {@code label} by the rest. */
        Card namedBy(String other, float otherConfidence, int... namedBy) {
            return new Card(corners, label, confidence, other, otherConfidence, seenBy, namedBy);
        }

        boolean seen(int view) {
            return seenBy == null || contains(seenBy, view);
        }

        boolean other(int view, Sphere.View v) {
            return namedBy == null ? v.forward[1] > 0.1 : contains(namedBy, view);
        }

        private static boolean contains(int[] views, int view) {
            for (int v : views) if (v == view) return true;
            return false;
        }
    }

    /** Sees each card whose corners are all ahead of the view and at least a third of whose box is in it. */
    private static SphereDetect.Model seeing(List<Sphere.View> views, Card... cards) {
        return (view) -> {
            List<YoloxDecoder.Detection> out = new ArrayList<>();
            double[] at = new double[2];
            int index = views.indexOf(view);
            for (Card card : cards) {
                if (!card.seen(index)) continue;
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
                boolean above = card.other(index, view);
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
            return decoded(out);
        };
    }

    /** {@code found}, the surest first, less any box the decoder would drop in one view: past 0.7 of a kept one, or 0.45 of one of its label. */
    private static List<YoloxDecoder.Detection> decoded(List<YoloxDecoder.Detection> found) {
        List<YoloxDecoder.Detection> order = new ArrayList<>(found);
        order.sort((a, b) -> Float.compare(b.confidence, a.confidence));
        List<YoloxDecoder.Detection> kept = new ArrayList<>();
        for (YoloxDecoder.Detection d : order) {
            boolean dropped = false;
            for (YoloxDecoder.Detection k : kept) {
                double w = Math.min(d.x + d.width, k.x + k.width) - Math.max(d.x, k.x);
                double h = Math.min(d.y + d.height, k.y + k.height) - Math.max(d.y, k.y);
                double both = w > 0 && h > 0 ? w * h : 0;
                double iou = both / (d.width * d.height + k.width * k.height - both);
                if (iou > YoloxDecoder.ANY_LABEL_IOU || (d.label.equals(k.label) && iou > YoloxDecoder.SAME_LABEL_IOU)) dropped = true;
            }
            if (!dropped) kept.add(d);
        }
        return kept;
    }

    private static List<SphereDetect.Found> detect(int maxResults, Card... cards) throws Exception {
        List<Sphere.View> views = SphereDetect.views(INPUT, INPUT);
        return SphereDetect.detect(views, seeing(views, cards), maxResults);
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
    public void rowM1ASubjectIsFoundOnceWhereverItIs() throws Exception {
        checkFoundOnce(SphereScene.Path.EDGE, 0);
        checkFoundOnce(SphereScene.Path.ABOVE, 45);
        checkFoundOnce(SphereScene.Path.BELOW, 45);
        checkFoundOnce(SphereScene.Path.OVERHEAD, 0);
        checkFoundOnce(SphereScene.Path.OVERHEAD, 20);
        checkFoundOnce(SphereScene.Path.UNDERFOOT, 70);
    }

    @Test
    public void rowM3ASubjectAcrossTheEdgesHasABoxRunningPastTheRightEdge() throws Exception {
        checkFoundOnce(SphereScene.Path.EDGE, 45);
        SphereScene scene = new SphereScene(SphereScene.Path.EDGE, 64, 32, 91);
        double[] box = detect(100, new Card(scene.corners(45), "chair", 0.9f)).get(0).box;
        assertTrue(box[0] < 1 && box[0] + box[2] > 1);
    }

    @Test
    public void rowM4ASubjectOverAPoleHasABoxAsWideAsTheFrame() throws Exception {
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
        return card(yaw, pitch, 10, 10, label, confidence);
    }

    /** A card {@code 2 × halfWide} by {@code 2 × halfHigh} degrees across its middle, its centre at {@code yaw}, {@code pitch}, upright. */
    private static Card card(double yaw, double pitch, double halfWide, double halfHigh, String label, float confidence) {
        double[] c = Sphere.direction(yaw, pitch);
        double[] up = Sphere.direction(yaw, pitch + 90);
        double[] right = Sphere.cross(up, c);
        double w = Math.tan(halfWide * Sphere.RAD);
        double h = Math.tan(halfHigh * Sphere.RAD);
        double[][] corners = new double[4][];
        int i = 0;
        for (int s = -1; s <= 1; s += 2) {
            for (int t = -1; t <= 1; t += 2) {
                corners[i++] = Sphere.unit(new double[] {
                    c[0] + s * w * right[0] + t * h * up[0],
                    c[1] + s * w * right[1] + t * h * up[1],
                    c[2] + s * w * right[2] + t * h * up[2]
                });
            }
        }
        return new Card(corners, label, confidence);
    }

    @Test
    public void rowM15SubjectsApartAreEachFoundTheMostConfidentFirstAndCapped() throws Exception {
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
    public void rowM14BoxesOverlappingAlmostWhollyAreOneSubjectWhateverTheirLabels() throws Exception {
        assertEquals(1, detect(100, card(5, 0, "chair", 0.9f), card(5.5, 0, "couch", 0.5f)).size());
        // Overlapping by half, with labels that differ, two.
        assertEquals(2, detect(100, card(5, 0, "chair", 0.9f), card(15, 0, "dog", 0.5f)).size());
    }

    @Test
    public void rowM5ASubjectNamedDifferentlyByTwoViewsIsFoundOnceByItsSurerName() throws Exception {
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

    /** The labels found, most confident first. */
    private static List<String> labels(List<SphereDetect.Found> found) {
        List<String> out = new ArrayList<>();
        for (SphereDetect.Found f : found) out.add(f.label);
        return out;
    }

    @Test
    public void rowM2APieceOneViewCutsOffIsTheSubjectAnotherViewSeesWhole() throws Exception {
        // At yaw 178° the view at 120° sees a third of the card, cut by its edge; the view at 180° all of it.
        assertEquals(1, detect(100, card(178, 0, "chair", 0.9f)).size());
    }

    @Test
    public void rowM6ASubjectNamedDifferentlyByViewsTurnedAboutAPoleIsFoundOnce() throws Exception {
        // Overhead, the four views at 60° above see all of it, each turned a quarter from the next.
        List<SphereDetect.Found> over = detect(100, card(0, 90, "chair", 0.6f).namedBy("bench", 0.8f, 7, 9));
        assertEquals(List.of("bench"), labels(over));
        List<SphereDetect.Found> near = detect(100, card(45, 80, "chair", 0.6f).namedBy("bench", 0.8f, 7, 9));
        assertEquals(List.of("bench"), labels(near));
        List<SphereDetect.Found> under = detect(100, card(0, -90, "chair", 0.6f).namedBy("bench", 0.8f, 11, 13));
        assertEquals(List.of("bench"), labels(under));
    }

    @Test
    public void rowM7APieceNamedDifferentlyFromTheWholeIsTheSameSubject() throws Exception {
        // Across the edges: the view at 120° names its third of the card a bench.
        assertEquals(List.of("chair"), labels(detect(100, card(178, 0, "chair", 0.6f).namedBy("bench", 0.8f, 2))));
        // The view at -120° sees half of the card at yaw 185°, and is surer of its name.
        assertEquals(List.of("bench"), labels(detect(100, card(185, 0, "chair", 0.3f).namedBy("bench", 1f, 4))));
    }

    /** A person 16° by 30° and a bag 4° square inside it, both seen whole by the views that see them. */
    private static void checkNestedAreApart(
        double yaw,
        double pitch,
        double bagYaw,
        double bagPitch,
        double halfWide,
        double halfHigh
    ) throws Exception {
        String at = "person at " + yaw + ", " + pitch;
        Card person = card(yaw, pitch, halfWide, halfHigh, "person", 0.7f);
        Card bag = card(bagYaw, bagPitch, 2, 2, "handbag", 0.8f);
        List<SphereDetect.Found> found = detect(100, person, bag);
        assertEquals(at, List.of("handbag", "person"), labels(found));
        assertEquals(at, 0.7f, found.get(1).confidence, 1e-6);
        double off = Sphere.angle(found.get(1).centre, Sphere.direction(yaw, pitch));
        assertTrue(at + ": the person " + off + "° off", off <= DIRECTION_BOUND);
        // The outer the surer.
        Card surePerson = card(yaw, pitch, halfWide, halfHigh, "person", 0.9f);
        assertEquals(at, List.of("person", "handbag"), labels(detect(100, surePerson, bag)));
    }

    @Test
    public void rowM9ASmallerSubjectOfAnotherLabelInsideALargerOneIsFoundApart() throws Exception {
        // The views at yaw 0° and 60° both see all of each.
        checkNestedAreApart(30, 0, 30, 4, 8, 15);
    }

    @Test
    public void rowM10NestedSubjectsOfTwoLabelsAreFoundApartAboveAcrossTheEdgesAndAtThePoles() throws Exception {
        checkNestedAreApart(0, 45, 3, 40, 6, 14);
        checkNestedAreApart(25, 15, 25, 19, 8, 15);
        checkNestedAreApart(180, 45, 183, 40, 6, 14);
        checkNestedAreApart(0, 84, 0, 80, 6, 14);
        checkNestedAreApart(90, -84, 90, -80, 6, 14);
    }

    @Test
    public void rowM11NestedSubjectsOfTwoLabelsEachSeenByOneViewAreFoundApart() throws Exception {
        Card person = card(30, 0, 8, 15, "person", 0.7f).seenOnlyBy(1);
        Card bag = card(30, 4, 2, 2, "handbag", 0.8f).seenOnlyBy(0);
        assertEquals(List.of("handbag", "person"), labels(detect(100, person, bag)));
    }

    @Test
    public void rowM17ASubjectInsideAPieceOfAnotherCutByItsViewIsFoundApart() throws Exception {
        // The view at yaw 0° sees the person cut by its edge, and is surer of it; the view at 60° sees only the bag.
        Card person = card(50, 0, 8, 15, "person", 0.9f).seenOnlyBy(0);
        Card bag = card(50, 4, 2, 2, "handbag", 0.6f).seenOnlyBy(1);
        assertEquals(List.of("person", "handbag"), labels(detect(100, person, bag)));
    }

    @Test
    public void rowM12TwoSubjectsOfTwoLabelsOverlappingByHalfInTheSameViewsAreFoundApart() throws Exception {
        // A rider on a horse: their boxes overlap past the same-label threshold, short of the any-label one.
        Card horse = card(30, 0, 10, 8, "horse", 0.8f);
        Card rider = card(30, 3, 8, 9, "person", 0.7f);
        assertEquals(List.of("horse", "person"), labels(detect(100, horse, rider)));
        assertEquals(
            List.of("horse", "person"),
            labels(detect(100, card(180, 45, 10, 8, "horse", 0.8f), card(180, 48, 8, 9, "person", 0.7f)))
        );
    }

    @Test
    public void rowM13TwoSubjectsOfOneLabelOneInFrontOfTheOtherAreFoundApart() throws Exception {
        Card adult = card(30, 0, 8, 15, "person", 0.8f);
        Card child = card(30, -6, 4, 7, "person", 0.7f);
        List<SphereDetect.Found> found = detect(100, adult, child);
        assertEquals(2, found.size());
        assertEquals(0.8f, found.get(0).confidence, 1e-6);
        assertEquals(0.7f, found.get(1).confidence, 1e-6);
    }

    @Test
    public void rowM18TwoSubjectsOfTwoLabelsOverlappingByHalfThatNoViewReturnsAsTwoAreFoundOnce() throws Exception {
        // The rider and the horse of the row before, each seen by a different view.
        Card horse = card(30, 0, 10, 8, "horse", 0.8f).seenOnlyBy(1);
        Card rider = card(30, 3, 8, 9, "person", 0.7f).seenOnlyBy(0);
        assertEquals(List.of("horse"), labels(detect(100, horse, rider)));
    }

    @Test
    public void rowM19TwoSubjectsOfOneLabelOverlappingByHalfEachSeenByADifferentViewAreFoundOnce() throws Exception {
        Card one = card(30, 0, 10, 8, "person", 0.8f).seenOnlyBy(1);
        Card other = card(30, 3, 8, 9, "person", 0.7f).seenOnlyBy(0);
        List<SphereDetect.Found> found = detect(100, one, other);
        assertEquals(List.of("person"), labels(found));
        assertEquals(0.8f, found.get(0).confidence, 1e-6);
    }

    /** One detection, {@code label}, whose direction is within the bound of {@code yaw}, {@code pitch}. */
    private static void checkJoined(List<SphereDetect.Found> found, String label, double yaw, double pitch) {
        assertEquals(List.of(label), labels(found));
        double off = Sphere.angle(found.get(0).centre, Sphere.direction(yaw, pitch));
        assertTrue(label + " " + off + "° off", off <= DIRECTION_BOUND);
    }

    @Test
    public void rowM22ASubjectOfAnotherLabelInsideALargerOneAndOverATenthOfItsSizeSeenByAnotherViewIsJoinedToIt() throws Exception {
        // A backpack 8° square on a person 16° by 30°, 13 % of its size: the surer label, on the box taken first.
        Card backpack = card(30, 4, 4, 4, "backpack", 0.8f).seenOnlyBy(0);
        checkJoined(detect(100, card(30, 0, 8, 15, "person", 0.7f).seenOnlyBy(1), backpack), "backpack", 30, 0);
        checkJoined(detect(100, card(30, 0, 8, 15, "person", 0.9f).seenOnlyBy(1), backpack), "person", 30, 0);
        // Nearer the middle of its view than the person is to its own, the backpack's box is taken first.
        Card nearer = card(20, 4, 4, 4, "backpack", 0.8f).seenOnlyBy(0);
        checkJoined(detect(100, card(20, 0, 8, 15, "person", 0.9f).seenOnlyBy(1), nearer), "person", 20, 4);
        // A backpack 7° square, about a tenth of the person, stays apart.
        Card smaller = card(30, 4, 3.5, 3.5, "backpack", 0.8f).seenOnlyBy(0);
        assertEquals(List.of("backpack", "person"), labels(detect(100, card(30, 0, 8, 15, "person", 0.7f).seenOnlyBy(1), smaller)));
    }

    @Test
    public void rowM23ASubjectOfOneLabelInsideAnotherSeenByAnotherViewIsJoinedToIt() throws Exception {
        Card adult = card(30, 0, 8, 15, "person", 0.8f).seenOnlyBy(1);
        // A child 8° by 14° before the adult, and a person 2° square inside it.
        for (Card inner : new Card[] { card(30, -6, 4, 7, "person", 0.7f).seenOnlyBy(0), card(30, 4, 1, 1, "person", 0.7f).seenOnlyBy(0) }) {
            List<SphereDetect.Found> found = detect(100, adult, inner);
            checkJoined(found, "person", 30, 0);
            assertEquals(0.8f, found.get(0).confidence, 1e-6);
        }
    }

    @Test
    public void rowsM1M2M7M9M12AtEveryFiveDegrees() throws Exception {
        List<String> bad = new ArrayList<>();
        for (double yaw = 0; yaw <= 180; yaw += 5) {
            for (double pitch = -85; pitch <= 85; pitch += 5) {
                String at = yaw + "," + pitch;
                if (detect(100, card(yaw, pitch, 2, 2, "handbag", 0.8f)).size() != 1) bad.add("M1 small " + at);
                if (detect(100, card(yaw, pitch, 6, 14, "person", 0.8f)).size() != 1) bad.add("M1 tall " + at);
                Card named = new Card(card(yaw, pitch, 6, 14, "chair", 0.6f).corners, "chair", 0.6f, "bench", 0.8f);
                if (detect(100, named).size() != 1) bad.add("M7 " + at);
                Card namedSmall = new Card(card(yaw, pitch, 2, 2, "chair", 0.6f).corners, "chair", 0.6f, "bench", 0.8f);
                if (detect(100, namedSmall).size() != 1) bad.add("M7 small " + at);
                Card[] nested = { card(yaw, pitch, 8, 15, "person", 0.7f), card(yaw, pitch + 4, 2, 2, "handbag", 0.8f) };
                if (!labels(detect(100, nested)).equals(List.of("handbag", "person"))) bad.add("M9 " + at);
                Card[] rider = { card(yaw, pitch, 10, 8, "horse", 0.8f), card(yaw, pitch + 3, 8, 9, "person", 0.7f) };
                List<String> want = oneViewReturnsBoth(rider) ? List.of("horse", "person") : List.of("horse");
                if (!labels(detect(100, rider)).equals(want)) bad.add("M12 " + at + " want " + want);
            }
        }
        assertEquals(List.of(), bad);
    }

    /** Whether the fake model returns every one of {@code cards} in some one view. */
    private static boolean oneViewReturnsBoth(Card... cards) throws Exception {
        List<Sphere.View> views = SphereDetect.views(INPUT, INPUT);
        SphereDetect.Model model = seeing(views, cards);
        for (Sphere.View view : views) {
            if (model.run(view).size() == cards.length) return true;
        }
        return false;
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
            30,
            new double[] { 0.4, 0.4, 0.2, 0.2 }
        );
        JSONObject box = f.json().getJSONObject("box");
        assertEquals(0, box.getDouble("x"), 0);
        assertEquals(0.1, box.getDouble("width"), 1e-9);
        JSONObject json = f.json();
        assertEquals(0, json.getDouble("yaw"), 0);
        assertEquals(30, json.getDouble("fieldOfView"), 0);
    }
}
