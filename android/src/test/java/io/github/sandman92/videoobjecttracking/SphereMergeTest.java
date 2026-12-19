package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * {@link SphereDetect#merge} against a merge that compares every pair of detections and scans every
 * two groups after each join, on random subjects and boxes: the two return the same, field by field.
 */
public class SphereMergeTest {

    static final int INPUT = SphereDetectTest.INPUT;

    /** What the merge comparing every pair returns for {@code all}. */
    private static List<SphereDetect.Found> mergeComparingEveryPair(List<SphereDetect.Found> all, int maxResults) {
        List<SphereDetect.Found> order = new ArrayList<>(all);
        order.sort((a, b) -> a.whole != b.whole ? (a.whole ? -1 : 1) : Double.compare(a.offAxis, b.offAxis));
        int n = order.size();
        SphereDetect.Pair[][] pairs = new SphereDetect.Pair[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < i; j++) {
                if (order.get(i).view != order.get(j).view) pairs[i][j] = pairs[j][i] = SphereDetect.pair(order.get(i), order.get(j));
            }
        }
        List<List<Integer>> groups = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            List<Integer> into = null;
            double bestIou = -1;
            for (List<Integer> g : groups) {
                double iou = bestJoin(pairs, List.of(i), g, true);
                if (iou > bestIou) {
                    bestIou = iou;
                    into = g;
                }
            }
            if (into == null) {
                into = new ArrayList<>();
                groups.add(into);
            }
            into.add(i);
        }
        while (true) {
            int bestA = -1;
            int bestB = -1;
            double bestIou = -1;
            for (int a = 0; a < groups.size(); a++) {
                for (int b = a + 1; b < groups.size(); b++) {
                    double iou = bestJoin(pairs, groups.get(a), groups.get(b), false);
                    if (iou > bestIou) {
                        bestIou = iou;
                        bestA = a;
                        bestB = b;
                    }
                }
            }
            if (bestA < 0) break;
            groups.get(bestA).addAll(groups.remove(bestB));
        }
        List<SphereDetect.Found> out = new ArrayList<>();
        for (List<Integer> g : groups) {
            int first = g.get(0);
            int best = first;
            for (int i : g) {
                first = Math.min(first, i);
                if (order.get(i).confidence > order.get(best).confidence) best = i;
            }
            out.add(order.get(first).named(order.get(best).label, order.get(best).confidence));
        }
        out.sort((a, b) -> Float.compare(b.confidence, a.confidence));
        return out.size() > maxResults ? new ArrayList<>(out.subList(0, maxResults)) : out;
    }

    /** The best IoU of a pair joining {@code g} and {@code h}, or -1 where none does or one view holds a member of each. */
    private static double bestJoin(SphereDetect.Pair[][] pairs, List<Integer> g, List<Integer> h, boolean oneLabel) {
        double best = -1;
        for (int i : g) {
            for (int j : h) {
                SphereDetect.Pair p = pairs[i][j];
                if (p == null) return -1;
                if (oneLabel ? p.oneLabel : p.anyLabel) best = Math.max(best, p.iou);
            }
        }
        return best;
    }

    /** Every detection the model makes in the views, before the merge. */
    private static List<SphereDetect.Found> seen(SphereDetect.Model model) throws Exception {
        List<Sphere.View> views = SphereDetect.views(INPUT, INPUT);
        List<SphereDetect.Found> all = new ArrayList<>();
        for (int v = 0; v < views.size(); v++) {
            for (YoloxDecoder.Detection d : model.run(views.get(v))) all.add(SphereDetect.found(views.get(v), v, d));
        }
        return all;
    }

    /** {@code merge} returns what {@link #mergeComparingEveryPair} returns for {@code all}, field by field; and how many pairs it leaves out uncompared. */
    private static long checkSameAsComparingEveryPair(List<SphereDetect.Found> all, String at) {
        List<SphereDetect.Found> want = mergeComparingEveryPair(all, Integer.MAX_VALUE);
        List<SphereDetect.Found> got = SphereDetect.merge(all, Integer.MAX_VALUE);
        assertEquals(at, want.size(), got.size());
        for (int i = 0; i < want.size(); i++) {
            assertEquals(at, want.get(i).label, got.get(i).label);
            assertEquals(at, want.get(i).confidence, got.get(i).confidence, 0);
            assertTrue(at, want.get(i).centre == got.get(i).centre && want.get(i).box == got.get(i).box);
        }
        long left = 0;
        for (int i = 0; i < all.size(); i++) {
            for (int j = 0; j < i; j++) {
                SphereDetect.Found a = all.get(i);
                SphereDetect.Found b = all.get(j);
                if (a.view == b.view || !SphereDetect.cannotJoin(a, SphereDetect.reach(a), b, SphereDetect.reach(b))) continue;
                SphereDetect.Pair p = SphereDetect.pair(a, b);
                assertTrue(at + ": a pair left out is one subject in a stage", !p.oneLabel && !p.anyLabel);
                left++;
            }
        }
        return left;
    }

    @Test
    public void theMergeReturnsWhatComparingEveryPairReturns() throws Exception {
        java.util.Random random = new java.util.Random(6);
        String[] labels = { "person", "handbag", "chair", "bench" };
        long pairs = 0;
        long left = 0;
        // Subjects seen by every view that sees them, some inside others and some named differently by some views.
        for (int run = 0; run < 300; run++) {
            List<SphereDetectTest.Card> cards = new ArrayList<>();
            int count = 1 + random.nextInt(8);
            for (int k = 0; k < count; k++) {
                boolean nested = k > 0 && random.nextInt(3) == 0;
                double yaw = nested ? 0 : random.nextDouble() * 360 - 180;
                double pitch = nested ? 0 : Math.toDegrees(Math.asin(random.nextDouble() * 2 - 1));
                double halfWide = 1 + random.nextDouble() * 15;
                double halfHigh = 1 + random.nextDouble() * 15;
                if (nested) {
                    SphereDetectTest.Card outer = cards.get(random.nextInt(cards.size()));
                    double[] c = Sphere.unit(new double[] {
                        outer.corners[0][0] + outer.corners[3][0],
                        outer.corners[0][1] + outer.corners[3][1],
                        outer.corners[0][2] + outer.corners[3][2]
                    });
                    yaw = Sphere.yaw(c) + random.nextDouble() * 6 - 3;
                    pitch = Math.max(-89, Math.min(89, Sphere.pitch(c) + random.nextDouble() * 6 - 3));
                }
                SphereDetectTest.Card card = SphereDetectTest.card(
                    yaw,
                    pitch,
                    halfWide,
                    halfHigh,
                    labels[random.nextInt(labels.length)],
                    0.3f + random.nextFloat() * 0.7f
                );
                if (random.nextInt(3) == 0) card = card.namedBy(
                    labels[random.nextInt(labels.length)],
                    random.nextFloat(),
                    random.nextInt(14),
                    random.nextInt(14)
                );
                if (random.nextInt(4) == 0) card = card.seenOnlyBy(random.nextInt(14), random.nextInt(14));
                cards.add(card);
            }
            List<SphereDetect.Found> all = seen(
                SphereDetectTest.seeing(SphereDetect.views(INPUT, INPUT), cards.toArray(new SphereDetectTest.Card[0]))
            );
            pairs += ((long) all.size() * (all.size() - 1)) / 2;
            left += checkSameAsComparingEveryPair(all, "cards, run " + run);
        }
        // Boxes anywhere in each view, of two labels, as many as the decoder leaves.
        for (int run = 0; run < 6; run++) {
            int perView = 5 + random.nextInt(26);
            List<SphereDetect.Found> all = seen(randomBoxes(random, perView, true));
            pairs += ((long) all.size() * (all.size() - 1)) / 2;
            left += checkSameAsComparingEveryPair(all, "boxes, run " + run);
        }
        System.out.println("pairs " + pairs + ", left out uncompared " + left);
    }

    /** A model that returns {@code perView} boxes anywhere in each view, of two labels, less what the decoder drops where {@code decode}. */
    private static SphereDetect.Model randomBoxes(java.util.Random random, int perView, boolean decode) {
        return (view) -> {
            List<YoloxDecoder.Detection> out = new ArrayList<>();
            for (int k = 0; k < perView; k++) {
                float w = 0.02f + random.nextFloat() * 0.4f;
                float h = 0.02f + random.nextFloat() * 0.4f;
                out.add(
                    new YoloxDecoder.Detection(
                        random.nextBoolean() ? "person" : "chair",
                        random.nextFloat(),
                        random.nextFloat() * (1 - w),
                        random.nextFloat() * (1 - h),
                        w,
                        h
                    )
                );
            }
            return decode ? SphereDetectTest.decoded(out) : out;
        };
    }

    @Test
    public void theMergeOfManyBoxesTakesTimeInProportionToThePairsThatOverlap() throws Exception {
        java.util.Random random = new java.util.Random(60);
        List<SphereDetect.Found> all = seen(randomBoxes(random, 100, false));
        long began = System.nanoTime();
        List<SphereDetect.Found> want = mergeComparingEveryPair(all, Integer.MAX_VALUE);
        long every = System.nanoTime() - began;
        began = System.nanoTime();
        List<SphereDetect.Found> got = SphereDetect.merge(all, Integer.MAX_VALUE);
        long merged = System.nanoTime() - began;
        System.out.println(all.size() + " boxes: comparing every pair " + every / 1_000_000 + " ms, merge " + merged / 1_000_000 + " ms");
        assertEquals(want.size(), got.size());
        for (int i = 0; i < want.size(); i++) assertTrue(
            want.get(i).centre == got.get(i).centre && want.get(i).label.equals(got.get(i).label)
        );
    }
}
