package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * A whole track over synthetic frames: forwards then backwards from the start frame, backwards
 * in pieces, the range respected, each side ending with one lost row, each point ending on its
 * own, the rows handed over as they are tracked, and the failures it reports instead of a path.
 */
public class TrackRunTest {

    private static final int W = 160;
    private static final int H = 90;
    private static final long FRAME_US = 33_333;

    /**
     * Smooth texture sliding right (1.5 px a frame unless told otherwise), at 30 fps unless told
     * otherwise; frames before {@code lostBefore} and from {@code lostFrom}
     * on are another picture. Keeps what was read, to check how much a track
     * reads.
     */
    private static final class Clip implements FrameReader {

        final List<LumaFrame> frames = new ArrayList<>();
        int decodes = 0;
        /** The time of every frame handed over, in order. */
        final List<Long> handed = new ArrayList<>();
        /** Per decode: from, to and how many frames it handed over. */
        final List<long[]> calls = new ArrayList<>();

        /** The most frames one decode ending before {@code us} handed over: what a piece held. */
        long mostBefore(long us) {
            long most = 0;
            for (long[] call : calls) if (call[1] < us) most = Math.max(most, call[2]);
            return most;
        }

        Clip(int count, int lostFrom) {
            this(count, lostFrom, FRAME_US);
        }

        Clip(int count, int lostFrom, long frameUs) {
            this(count, -1, lostFrom, frameUs, 1.5f);
        }

        /** {@code speed}: pixels a frame; slower for long clips, so the texture lasts. */
        Clip(int count, int lostBefore, int lostFrom, long frameUs, float speed) {
            float[] a = texture(1);
            float[] b = texture(2);
            for (int f = 0; f < count; f++) {
                byte[] data = new byte[W * H];
                boolean lost = f < lostBefore || f >= lostFrom;
                float[] src = lost ? b : a;
                float dx = lost ? 0 : speed * f;
                for (int y = 0; y < H; y++) {
                    for (int x = 0; x < W; x++) {
                        data[y * W + x] = (byte) Math.round(OpticalFlow.sample(src, W + 200, H, x - dx + 100, y));
                    }
                }
                frames.add(new LumaFrame(W, H, data, f * frameUs));
            }
        }

        static float[] texture(long seed) {
            Random random = new Random(seed);
            int cols = (W + 200) / 5 + 2;
            int rows = H / 5 + 2;
            float[] grid = new float[cols * rows];
            for (int i = 0; i < grid.length; i++) grid[i] = 30 + random.nextInt(196);
            float[] out = new float[(W + 200) * H];
            for (int y = 0; y < H; y++) {
                for (int x = 0; x < W + 200; x++) {
                    out[y * (W + 200) + x] = OpticalFlow.sample(grid, cols, rows, x / 5f, y / 5f);
                }
            }
            return out;
        }

        @Override
        public long durationUs() {
            return frames.isEmpty() ? 0 : frames.get(frames.size() - 1).timeUs + 1;
        }

        @Override
        public int width() {
            return W;
        }

        @Override
        public int height() {
            return H;
        }

        @Override
        public void decode(long fromUs, long toUs, long minGapUs, Sink sink) throws InterruptedException {
            decodes++;
            long last = Long.MIN_VALUE;
            long[] call = { fromUs, toUs, 0 };
            calls.add(call);
            for (LumaFrame frame : frames) {
                if (frame.timeUs < fromUs) continue;
                if (frame.timeUs > toUs) return;
                if (last != Long.MIN_VALUE && frame.timeUs - last < minGapUs) continue;
                last = frame.timeUs;
                handed.add(frame.timeUs);
                call[2]++;
                if (!sink.frame(frame)) return;
            }
        }

        @Override
        public void close() {}
    }

    private static final TrackRun.Listener RUN = new TrackRun.Listener() {
        @Override
        public boolean stopped() {
            return false;
        }

        @Override
        public void progress(double done) {}
    };

    private static final FrameReader.Opener NONE = () -> {
        throw new FrameReader.Unreadable("not opened in this test");
    };

    private static TrackRun points(float[] coords, long startTimeUs, long rangeStartUs, long rangeEndUs, long buffer) {
        return new TrackRun(NONE, coords, false, startTimeUs, rangeStartUs, rangeEndUs, buffer);
    }

    private static TrackRun points(float[] coords, long startTimeUs) {
        return points(coords, startTimeUs, 0, Long.MAX_VALUE, TrackRun.BUFFER_BYTES);
    }

    /** Normalised x of a pixel column. */
    private static float nx(float px) {
        return (px + 0.5f) / W;
    }

    private static int indexAt(List<TrackRow> rows, long timeUs) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).timeUs == timeUs) return i;
        return -1;
    }

    @Test
    public void tracksForwardsThenBackwardsFromTheStartFrameAcrossPieces() throws Exception {
        Clip clip = new Clip(90, Integer.MAX_VALUE);
        // Room for ten frames a piece, so going back from 1.5 s takes several.
        List<TrackRow> rows = points(new float[] { nx(70), 0.5f }, 1_500_000, 0, Long.MAX_VALUE, 10L * W * H)
            .run(clip, RUN)
            .rows();
        assertEquals(90, rows.size());
        assertEquals(0, rows.get(0).timeUs);
        assertEquals(89 * FRAME_US, rows.get(89).timeUs);
        for (TrackRow row : rows) assertTrue("followed the whole way", row.anyTracked());
        // The start frame on its own, then forwards in one read, then 1.5 s back in pieces of ten frames.
        assertEquals("read in pieces", 1 + 1 + 5, clip.decodes);
        assertTrue("forwards is read before anything behind the start frame", clip.calls.get(1)[0] > 1_500_000 - FRAME_US);
        assertTrue("no piece holds more than fits", clip.mostBefore(1_500_000 - FRAME_US) <= 10);
        // Where it is at the start and the end: the texture moved 1.5 px a frame.
        assertEquals(nx(70 - 1.5f * 45), rows.get(0).values[0], 0.6 / W);
        assertEquals(nx(70 + 1.5f * 44), rows.get(89).values[0], 0.6 / W);
    }

    @Test
    public void theStartFrameIsTheFrameShownAtTheStartTime() throws Exception {
        Clip clip = new Clip(30, Integer.MAX_VALUE);
        // 0.51 s falls between frames 15 (0.4999 s) and 16 (0.5333 s): frame 15 is showing.
        String json = points(new float[] { 0.5f, 0.5f }, 510_000)
            .run(clip, RUN)
            .toJson();
        assertTrue(json, json.startsWith("{\"startTimeMs\":499.995,"));
    }

    @Test
    public void theStartFrameIsShownAtTheStartTimeWhenTheRangeBeginsThere() throws Exception {
        Clip clip = new Clip(30, Integer.MAX_VALUE);
        List<TrackRow> rows = points(new float[] { 0.5f, 0.5f }, 510_000, 510_000, Long.MAX_VALUE, TrackRun.BUFFER_BYTES)
            .run(clip, RUN)
            .rows();
        assertEquals("the frame showing, not the next one", 15 * FRAME_US, rows.get(0).timeUs);
    }

    @Test
    public void theStartFrameIsKeptOnFootageFasterThanTheSampling() throws Exception {
        // 60 fps: thinning to 30 a second counted from the piece's start keeps only even frames.
        long frameUs = 16_667;
        Clip clip = new Clip(120, Integer.MAX_VALUE, frameUs);
        long startUs = 61 * frameUs;
        List<TrackRow> rows = points(new float[] { 0.5f, 0.5f }, startUs)
            .run(clip, RUN)
            .rows();
        int start = indexAt(rows, startUs);
        assertTrue("the start frame is a row", start >= 0);
        assertTrue(rows.get(start).anyTracked());
        // The first row forwards is the next frame at least 30 ms on.
        long gap = rows.get(start + 1).timeUs - startUs;
        assertTrue(gap >= 30_000 && gap < 34_000);
        // Backwards too, counted from the start frame: frames 59, 57, … until the point slides
        // out of the picture, where one lost row ends that side.
        assertTrue("rows back: " + start, start >= 20);
        assertFalse(rows.get(0).anyTracked());
        for (int k = 1; k <= start; k++) {
            assertEquals("row " + k + " back", (61 - 2 * k) * frameUs, rows.get(start - k).timeUs);
            if (k < start) assertTrue(rows.get(start - k).anyTracked());
        }
    }

    @Test
    public void goingBackStopsReadingAtTheLoss() throws Exception {
        // 8 s; the picture before frame 150 (5 s) is another one, so going back
        // from the start frame at 156 the point is lost on frame 149.
        Clip clip = new Clip(240, 150, Integer.MAX_VALUE, FRAME_US, 0.3f);
        List<TrackRow> rows = points(new float[] { 0.5f, 0.5f }, 156 * FRAME_US)
            .run(clip, RUN)
            .rows();
        long lostAt = 149 * FRAME_US;
        assertEquals("the path begins with the lost row", lostAt, rows.get(0).timeUs);
        assertFalse(rows.get(0).anyTracked());
        assertEquals(150 * FRAME_US, rows.get(1).timeUs);
        assertTrue(rows.get(1).anyTracked());
        long earliest = Long.MAX_VALUE;
        for (long time : clip.handed) earliest = Math.min(earliest, time);
        assertTrue("read " + (lostAt - earliest) / 1000 + " ms past the loss", lostAt - earliest <= TrackRun.PIECE_US);
        // Nowhere near the start of the range.
        assertTrue(earliest > 2_500_000);
    }

    @Test
    public void goingBackReadsAllTheWayWhenNothingIsLost() throws Exception {
        Clip clip = new Clip(240, -1, Integer.MAX_VALUE, FRAME_US, 0.3f);
        List<TrackRow> rows = points(new float[] { 0.5f, 0.5f }, 200 * FRAME_US)
            .run(clip, RUN)
            .rows();
        assertEquals(0, rows.get(0).timeUs);
        assertEquals(240, rows.size());
        for (TrackRow row : rows) assertTrue("no lost row when the subject is followed to both ends", row.anyTracked());
    }

    @Test
    public void denseFootageGetsShorterPiecesAndTheSameSampling() throws Exception {
        // 240 fps, room for 20 frames: a 2 s piece would hold 480.
        long frameUs = 4_167;
        Clip clip = new Clip(600, -1, Integer.MAX_VALUE, frameUs, 0.15f);
        long startUs = 400 * frameUs;
        List<TrackRow> rows = points(new float[] { 0.5f, 0.5f }, startUs, 0, Long.MAX_VALUE, 20L * W * H)
            .run(clip, RUN)
            .rows();
        assertTrue("held at most what fits, and one over", clip.mostBefore(startUs) <= 21);
        int start = indexAt(rows, startUs);
        assertTrue(start > 0);
        // Every eighth frame (33 ms) back from the start frame, to the beginning.
        for (int k = 1; k <= start; k++) {
            assertEquals("row " + k + " back", (400 - 8 * k) * frameUs, rows.get(start - k).timeUs);
        }
        assertEquals(400 - 8 * start, 0);
    }

    @Test
    public void nothingToFollowIsAnsweredFromTheStartFrameAlone() throws Exception {
        Clip flat = new Clip(90, Integer.MAX_VALUE);
        for (LumaFrame frame : flat.frames) java.util.Arrays.fill(frame.data, (byte) 100);
        long startUs = 45 * FRAME_US;
        try {
            points(new float[] { 0.5f, 0.5f }, startUs).run(flat, RUN);
            fail("expected nothing to follow");
        } catch (TrackRun.Failure failure) {
            assertEquals(TrackRun.REASON_NOTHING, failure.reason);
            assertEquals("the reason says which point", "Nothing to follow under point 1", failure.getMessage());
        }
        assertEquals(1, flat.decodes);
        for (long time : flat.handed) assertTrue(time <= startUs && startUs - time <= 100_000);
        assertTrue(flat.handed.size() <= 4);
    }

    @Test
    public void theStartFrameCheckGivesTheSameAnswerAndReadsOnlyTheStartFrame() throws Exception {
        Clip clip = new Clip(90, Integer.MAX_VALUE);
        for (LumaFrame frame : clip.frames) {
            for (int y = 0; y < H; y++) for (int x = W / 2; x < W; x++) frame.data[y * W + x] = 100;
        }
        long startUs = 45 * FRAME_US;
        // A point on the texture can be followed: no answer, and no more read.
        points(new float[] { 0.2f, 0.5f }, startUs).check(clip);
        assertEquals(1, clip.decodes);
        assertTrue(clip.handed.size() <= 4);
        // One on the flat half can't, and is named.
        try {
            points(new float[] { 0.2f, 0.5f, 0.8f, 0.5f }, startUs).check(clip);
            fail("expected nothing to follow");
        } catch (TrackRun.Failure failure) {
            assertEquals(TrackRun.REASON_NOTHING, failure.reason);
            assertEquals(1, failure.point);
        }
        // A start time with no frame is still unreadable.
        Clip empty = new Clip(0, Integer.MAX_VALUE);
        try {
            points(new float[] { 0.5f, 0.5f }, 0).check(empty);
            fail("expected unreadable");
        } catch (TrackRun.Failure failure) {
            assertEquals(TrackRun.REASON_UNREADABLE, failure.reason);
        }
    }

    @Test
    public void sparseFootageStartsOnTheLastFrameBeforeAGap() throws Exception {
        // No frames from 0.5 s to 3.5 s: at 3 s the frame showing is the one at
        // about 0.5 s, 2.5 s back, past the first two looks.
        Clip clip = new Clip(150, Integer.MAX_VALUE);
        clip.frames.removeIf((frame) -> frame.timeUs > 500_000 && frame.timeUs < 3_500_000);
        String json = points(new float[] { 0.6f, 0.5f }, 3_000_000)
            .run(clip, RUN)
            .toJson();
        assertTrue(json, json.startsWith("{\"startTimeMs\":499.995,"));
    }

    @Test
    public void staysInsideTheRange() throws Exception {
        Clip clip = new Clip(90, Integer.MAX_VALUE);
        List<TrackRow> rows = points(new float[] { 0.4f, 0.5f }, 1_000_000, 500_000, 2_000_000, TrackRun.BUFFER_BYTES)
            .run(clip, RUN)
            .rows();
        long first = rows.get(0).timeUs;
        long last = rows.get(rows.size() - 1).timeUs;
        assertTrue(first >= 500_000 && first < 534_000);
        assertTrue(last <= 2_000_000 && last > 1_966_000);
    }

    @Test
    public void aSideEndsWithOneLostRowAtTheFirstFrameWithoutTheSubject() throws Exception {
        // The picture changes at frame 60 (2 s): forwards, frame 59 is the last one followed.
        Clip clip = new Clip(90, 60);
        TrackPath path = points(new float[] { 0.3f, 0.4f, 0.6f, 0.6f }, 1_000_000).run(clip, RUN);
        List<TrackRow> rows = path.rows();
        TrackRow last = rows.get(rows.size() - 1);
        assertEquals("no row follows the lost one", 60 * FRAME_US, last.timeUs);
        assertFalse(last.anyTracked());
        assertEquals(0f, last.confidence, 0f);
        TrackRow before = rows.get(rows.size() - 2);
        assertEquals(59 * FRAME_US, before.timeUs);
        assertTrue(before.tracked[0] && before.tracked[1]);
        // The other side is not affected: followed back to the first frame.
        assertEquals(0, rows.get(0).timeUs);
        assertTrue(rows.get(0).anyTracked());
        int lost = 0;
        for (TrackRow row : rows) if (!row.anyTracked()) lost++;
        assertEquals(1, lost);
        String json = path.toJson();
        assertTrue(json, json.endsWith("\"state\":\"lost\",\"confidence\":0,\"points\":[{\"state\":\"lost\"},{\"state\":\"lost\"}]}]}"));
    }

    @Test
    public void eachPointEndsOnItsOwn() throws Exception {
        // From frame 40 the right half of the picture is another one: the point there is lost,
        // the one on the left is followed to the end.
        Clip clip = new Clip(90, -1, Integer.MAX_VALUE, FRAME_US, 0.3f);
        float[] other = Clip.texture(2);
        for (int f = 40; f < 90; f++) {
            byte[] data = clip.frames.get(f).data;
            for (int y = 0; y < H; y++) {
                for (int x = W / 2; x < W; x++) data[y * W + x] = (byte) Math.round(other[y * (W + 200) + x + 100]);
            }
        }
        List<TrackRow> rows = points(new float[] { nx(30), 0.5f, nx(120), 0.5f }, 0)
            .run(clip, RUN)
            .rows();
        assertEquals("the track runs to the end on its other point", 90, rows.size());
        for (int f = 0; f < 90; f++) {
            TrackRow row = rows.get(f);
            assertTrue("frame " + f, row.tracked[0]);
            assertEquals("frame " + f, f < 40, row.tracked[1]);
            assertTrue(row.confidence > 0.5f && row.confidence <= 1f);
        }
        StringBuilder json = new StringBuilder();
        rows.get(40).appendJson(json);
        assertTrue(
            json.toString(),
            json
                .toString()
                .matches(
                    "\\{\"timeMs\":1333\\.32,\"state\":\"tracked\",\"confidence\":0\\.\\d+," +
                        "\"points\":\\[\\{\"state\":\"tracked\",\"x\":0\\.\\d+,\"y\":0\\.\\d+\\},\\{\"state\":\"lost\"\\}\\]\\}"
                )
        );
    }

    @Test
    public void aBoxTracksToo() throws Exception {
        Clip clip = new Clip(60, Integer.MAX_VALUE);
        TrackPath path = new TrackRun(
            NONE,
            new float[] { 0.3f, 0.3f, 0.3f, 0.4f },
            true,
            1_000_000,
            0,
            Long.MAX_VALUE,
            TrackRun.BUFFER_BYTES
        ).run(clip, RUN);
        List<TrackRow> rows = path.rows();
        int start = indexAt(rows, 30 * FRAME_US);
        TrackRow row = rows.get(start);
        assertTrue(row.isBox);
        assertEquals("the box as drawn, on the start frame", 0.3f, row.values[0], 1e-4f);
        assertEquals(0.3f, row.values[1], 1e-4f);
        assertEquals(0.3f, row.values[2], 1e-4f);
        assertEquals(0.4f, row.values[3], 1e-4f);
        assertEquals(1f, row.confidence, 0f);
        // One frame on, it has moved with the texture: 1.5 px to the right.
        assertEquals(0.3f + 1.5f / W, rows.get(start + 1).values[0], 0.6f / W);
        assertTrue(
            path.toJson(),
            path
                .toJson()
                .contains(
                    "{\"timeMs\":999.99,\"state\":\"tracked\",\"confidence\":1,\"box\":{\"x\":0.3,\"y\":0.3,\"width\":0.3,\"height\":0.4}}"
                )
        );
    }

    @Test
    public void reportsWhatCantBeFollowedInsteadOfAPath() throws Exception {
        Clip flat = new Clip(30, Integer.MAX_VALUE);
        // Flatten the right half of every frame.
        for (LumaFrame frame : flat.frames) {
            for (int y = 0; y < H; y++) for (int x = W / 2; x < W; x++) frame.data[y * W + x] = 100;
        }
        try {
            points(new float[] { 0.2f, 0.5f, 0.8f, 0.5f }, 500_000).run(flat, RUN);
            fail("expected nothing to follow");
        } catch (TrackRun.Failure failure) {
            assertEquals(TrackRun.REASON_NOTHING, failure.reason);
            assertEquals(1, failure.point);
            assertEquals("Nothing to follow under point 2", failure.getMessage());
        }
        try {
            new TrackRun(NONE, new float[] { 0.6f, 0.2f, 0.3f, 0.5f }, true, 500_000, 0, Long.MAX_VALUE, TrackRun.BUFFER_BYTES).run(
                flat,
                RUN
            );
            fail("expected nothing to follow");
        } catch (TrackRun.Failure failure) {
            assertEquals(TrackRun.REASON_NOTHING, failure.reason);
            assertEquals(-1, failure.point);
            assertEquals("Nothing to follow in the box", failure.getMessage());
        }
    }

    @Test
    public void aFileThatCannotBeOpenedIsUnreadable() throws Exception {
        try {
            new TrackRun(
                () -> {
                    throw new FrameReader.Unreadable("no video track");
                },
                new float[] { 0.5f, 0.5f },
                false,
                0,
                0,
                Long.MAX_VALUE,
                TrackRun.BUFFER_BYTES
            ).run(RUN);
            fail();
        } catch (TrackRun.Failure failure) {
            assertEquals(TrackRun.REASON_UNREADABLE, failure.reason);
            assertEquals("The device cannot read this file as video: no video track", failure.getMessage());
        }
    }

    @Test(expected = TrackRun.Stopped.class)
    public void aStoppedTrackGivesNoPath() throws Exception {
        Clip clip = new Clip(60, Integer.MAX_VALUE);
        int[] frames = { 0 };
        points(new float[] { 0.5f, 0.5f }, 1_000_000).run(
            clip,
            new TrackRun.Listener() {
                @Override
                public boolean stopped() {
                    return ++frames[0] > 10;
                }

                @Override
                public void progress(double done) {}
            }
        );
    }

    @Test
    public void progressRunsFromZeroToOne() throws Exception {
        Clip clip = new Clip(60, Integer.MAX_VALUE);
        List<Double> seen = new ArrayList<>();
        points(new float[] { 0.5f, 0.5f }, 1_000_000).run(
            clip,
            new TrackRun.Listener() {
                @Override
                public boolean stopped() {
                    return false;
                }

                @Override
                public void progress(double done) {
                    seen.add(done);
                }
            }
        );
        for (int i = 1; i < seen.size(); i++) assertTrue(seen.get(i) >= seen.get(i - 1) - 1e-9);
        assertTrue(seen.get(0) < 0.1);
        assertEquals(1.0, seen.get(seen.size() - 1), 0.05);
    }

    /** What a listener is handed: each batch with its side. */
    private static final class Batches implements TrackRun.Listener {

        final List<Boolean> sides = new ArrayList<>();
        final List<List<TrackRow>> batches = new ArrayList<>();

        @Override
        public boolean stopped() {
            return false;
        }

        @Override
        public void progress(double done) {}

        @Override
        public void rows(boolean forward, List<TrackRow> batch) {
            sides.add(forward);
            batches.add(batch);
        }

        List<TrackRow> side(boolean forward) {
            List<TrackRow> rows = new ArrayList<>();
            for (int i = 0; i < batches.size(); i++) if (sides.get(i) == forward) rows.addAll(batches.get(i));
            return rows;
        }
    }

    @Test
    public void rowsAreHandedOverForwardsFirstInTimeOrderThenBackwardsLatestFirst() throws Exception {
        // Lost going forwards at frame 70, followed back to the first frame.
        Clip clip = new Clip(90, 70);
        Batches seen = new Batches();
        long startUs = 30 * FRAME_US;
        TrackPath path = points(new float[] { 0.4f, 0.5f }, startUs).run(clip, seen);

        int firstBackward = seen.sides.indexOf(false);
        assertTrue("there is a backward part", firstBackward > 0);
        for (int i = firstBackward; i < seen.sides.size(); i++) assertFalse("no forward batch after a backward one", seen.sides.get(i));
        for (List<TrackRow> batch : seen.batches) assertTrue(!batch.isEmpty() && batch.size() <= TrackRun.BATCH);

        List<TrackRow> forward = seen.side(true);
        assertEquals("the start frame's row comes first", startUs, forward.get(0).timeUs);
        for (int i = 1; i < forward.size(); i++) assertTrue(forward.get(i).timeUs > forward.get(i - 1).timeUs);
        assertEquals("the forward part ends with its lost row", 70 * FRAME_US, forward.get(forward.size() - 1).timeUs);
        assertFalse(forward.get(forward.size() - 1).anyTracked());

        List<TrackRow> backward = seen.side(false);
        assertEquals(29 * FRAME_US, backward.get(0).timeUs);
        for (int i = 1; i < backward.size(); i++) assertTrue(backward.get(i).timeUs < backward.get(i - 1).timeUs);
        assertEquals(0, backward.get(backward.size() - 1).timeUs);

        // The finished path holds the same rows as were handed over.
        List<TrackRow> rows = path.rows();
        assertEquals(forward.size() + backward.size(), rows.size());
        for (int i = 0; i < backward.size(); i++) assertSame(backward.get(backward.size() - 1 - i), rows.get(i));
        for (int i = 0; i < forward.size(); i++) assertSame(forward.get(i), rows.get(backward.size() + i));
    }

    @Test
    public void aRangeThatBeginsAtTheStartFrameHasNoBackwardPart() throws Exception {
        Clip clip = new Clip(60, Integer.MAX_VALUE);
        Batches seen = new Batches();
        long startUs = 30 * FRAME_US;
        List<TrackRow> rows = points(new float[] { 0.4f, 0.5f }, startUs, startUs, Long.MAX_VALUE, TrackRun.BUFFER_BYTES)
            .run(clip, seen)
            .rows();
        assertFalse(seen.sides.contains(false));
        assertEquals(startUs, rows.get(0).timeUs);
        assertEquals(30, rows.size());
        assertEquals("the start frame and the forward read, nothing behind", 2, clip.decodes);
    }
}
