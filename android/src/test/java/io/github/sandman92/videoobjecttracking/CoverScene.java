package io.github.sandman92.videoobjecttracking;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Generated frames for find-again: a textured square moving right over a textured background,
 * behind one or more striped covers the height of the frame, and a dark textured square of
 * another look standing still where it is never covered. A scripted detector names both
 * {@code thing} where at least half of each is in view. {@code CoverScene.swift} is the same.
 */
final class CoverScene implements FrameReader {

    static final int W = 160;
    static final int H = 90;
    static final int SIDE = 24;
    static final long FRAME_US = 33_333;
    static final String LABEL = "thing";

    final int frames;
    final float speed;
    final float startX;
    final float top = 12;
    /** Left and right edges of each cover, pixels. */
    final float[][] covers;
    /** The second square's top-left corner, or null for none. */
    final float[] second;
    private final float[] background = KnownMotion.texture(7, W, H, 5);
    private final float[] subject = KnownMotion.texture(11, SIDE, SIDE, 3);
    private final float[] other = dark(SIDE);
    private final List<LumaFrame> cache = new ArrayList<>();

    CoverScene(int frames, float startX, float speed, float[][] covers, float[] second) {
        this.frames = frames;
        this.startX = startX;
        this.speed = speed;
        this.covers = covers;
        this.second = second;
        for (int f = 0; f < frames; f++) cache.add(new LumaFrame(W, H, luma(f), timeUs(f)));
    }

    /** One cover from 70 to 130 px, the square from 10 px at 1.5 px a frame for {@code frames} frames. */
    static CoverScene one(int frames, boolean withSecond) {
        return new CoverScene(frames, 10, 1.5f, new float[][] { { 70, 130 } }, withSecond ? new float[] { 128, 60 } : null);
    }

    private static float[] dark(int side) {
        Random random = new Random(3);
        float[] out = new float[side * side];
        for (int i = 0; i < out.length; i++) out[i] = 4 + random.nextInt(36);
        return out;
    }

    static long timeUs(int frame) {
        return frame * FRAME_US;
    }

    static int frameAt(long timeUs) {
        return (int) Math.round((double) timeUs / FRAME_US);
    }

    /** The square's left edge on {@code frame}: it stops at the right edge. */
    float left(int frame) {
        return Math.min(startX + speed * frame, W - SIDE - 1);
    }

    /** The square's true box, fractions of the frame. */
    float[] box(int frame) {
        return new float[] { left(frame) / W, top / H, (float) SIDE / W, (float) SIDE / H };
    }

    /** How much of the square's width no cover hides, 0 to 1. */
    float visible(int frame) {
        float l = left(frame);
        float r = l + SIDE;
        float hidden = 0;
        for (float[] cover : covers) hidden += Math.max(0, Math.min(r, cover[1]) - Math.max(l, cover[0]));
        return 1 - hidden / SIDE;
    }

    private boolean covered(int x) {
        for (float[] cover : covers) if (x >= cover[0] && x < cover[1]) return true;
        return false;
    }

    private byte[] luma(int frame) {
        byte[] out = new byte[W * H];
        float left = left(frame);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                float value;
                if (covered(x)) {
                    value = ((x + y) / 4) % 2 == 0 ? 150 : 110;
                } else if (x >= left && x <= left + SIDE - 1 && y >= top && y <= top + SIDE - 1) {
                    value = OpticalFlow.sample(subject, SIDE, SIDE, x - left, y - top);
                } else if (second != null && x >= second[0] && x < second[0] + SIDE && y >= second[1] && y < second[1] + SIDE) {
                    value = other[(int) (y - second[1]) * SIDE + (int) (x - second[0])];
                } else {
                    value = background[y * W + x];
                }
                out[y * W + x] = (byte) Math.round(value);
            }
        }
        return out;
    }

    /** What the scripted detector finds on {@code frame}: the square at least half in view, and the second square. */
    List<YoloxDecoder.Detection> detections(int frame, String label) {
        List<YoloxDecoder.Detection> found = new ArrayList<>();
        if (label != null && !LABEL.equals(label)) return found;
        if (visible(frame) >= 0.5f) {
            float[] b = box(frame);
            found.add(new YoloxDecoder.Detection(LABEL, 0.9f, b[0], b[1], b[2], b[3]));
        }
        if (second != null) {
            found.add(new YoloxDecoder.Detection(LABEL, 0.8f, second[0] / W, second[1] / H, (float) SIDE / W, (float) SIDE / H));
        }
        return found;
    }

    /** The first frame at or after {@code from} where the square is entirely hidden, or -1. */
    int firstHidden(int from) {
        for (int f = from; f < frames; f++) if (visible(f) <= 0) return f;
        return -1;
    }

    /** The first frame after {@code from} where the square is entirely in view again, or -1. */
    int firstBack(int from) {
        for (int f = from; f < frames; f++) if (visible(f) >= 1) return f;
        return -1;
    }

    @Override
    public long durationUs() {
        return timeUs(frames - 1) + 1;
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
        long last = Long.MIN_VALUE;
        for (LumaFrame frame : cache) {
            if (frame.timeUs < fromUs) continue;
            if (frame.timeUs > toUs) return;
            if (last != Long.MIN_VALUE && frame.timeUs - last < minGapUs) continue;
            last = frame.timeUs;
            if (!sink.frame(frame)) return;
        }
    }

    @Override
    public void close() {}
}
