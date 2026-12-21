package io.github.sandman92.videoobjecttracking;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.PriorityQueue;

/**
 * Decodes a video's frames for the tracker: brightness, and the colour planes for a track that
 * finds its subject again, {@link #SHORT_SIDE} on the short side ({@link #SPHERE_SHORT_SIDE} for
 * an equirectangular video), turned upright. {@code docs/how-it-works.md} → "Frames".
 */
final class FrameSource implements FrameReader {

    /** Short side of a tracking frame, pixels. A 1080p frame is 640 × 360. */
    static final int SHORT_SIDE = 360;
    /** Short side of an equirectangular tracking frame: 4 pixels a degree, which the tracker's views are cut from. */
    static final int SPHERE_SHORT_SIDE = 720;

    /** Past this long without the decoder taking or giving a buffer, give up on it. */
    static final long STALL_MS = 10_000;

    /**
     * How long the decoder has gone without taking or giving a buffer. A gap between two polls
     * counts for {@link #POLL_MS} at most: the system can freeze a background process for minutes.
     */
    static final class Stall {

        static final long POLL_MS = 100;

        private long idleMs = 0;
        private long polledAt;

        Stall(long nowMs) {
            polledAt = nowMs;
        }

        void progressed() {
            idleMs = 0;
        }

        /** Whether the decoder has stalled, as of a poll at {@code nowMs}. */
        boolean poll(long nowMs) {
            idleMs += Math.max(0, Math.min(POLL_MS, nowMs - polledAt));
            polledAt = nowMs;
            return idleMs > STALL_MS;
        }
    }

    private final MediaExtractor extractor = new MediaExtractor();
    /** Whether the decoder has been fed since it started, so needs a flush before the next range. */
    private boolean used = false;
    private final MediaCodec codec;
    private final int rotation;
    private final long durationUs;
    /** Tracking frame size before turning upright. */
    private final int scaledWidth;
    private final int scaledHeight;
    /** Whether frames carry their colour planes too. */
    private final boolean colour;
    private final int codedWidth;
    private final int codedHeight;
    private final ColorFrames.Tags fileTags;
    /** The decoder's colour conversion, read from its output at the first frame. */
    private Letterbox.Matrix matrix;

    /** {@code video}: an absolute path, a {@code file://} URL or a {@code content://} URI. */
    FrameSource(Context context, String video) throws Unreadable {
        this(context, video, SHORT_SIDE, false);
    }

    /** Frames {@code shortSide} pixels on their short side, at most. */
    FrameSource(Context context, String video, int shortSide) throws Unreadable {
        this(context, video, shortSide, false);
    }

    /**
     * Frames {@code shortSide} pixels on their short side, at most. {@code colour}: hand over each
     * frame's colour planes as well as its brightness.
     */
    FrameSource(Context context, String video, int shortSide, boolean colour) throws Unreadable {
        this.colour = colour;
        MediaCodec decoder = null;
        try {
            VideoFile.open(context, video, extractor);
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    format = candidate;
                    break;
                }
            }
            if (format == null) throw new Unreadable("no video track");
            int width = format.getInteger(MediaFormat.KEY_WIDTH);
            int height = format.getInteger(MediaFormat.KEY_HEIGHT);
            if (width <= 0 || height <= 0) throw new Unreadable("no frame size");
            codedWidth = width;
            codedHeight = height;
            fileTags = ColorFrames.Tags.of(format);
            rotation = format.containsKey(MediaFormat.KEY_ROTATION) ? ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360 : 0;
            durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            float scale = Math.min(1f, (float) shortSide / Math.min(width, height));
            scaledWidth = Math.max(1, Math.round(width * scale));
            scaledHeight = Math.max(1, Math.round(height * scale));
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            decoder.configure(format, null, null, 0);
            decoder.start();
            codec = decoder;
        } catch (Unreadable error) {
            release(decoder);
            extractor.release();
            throw error;
        } catch (Exception error) {
            release(decoder);
            extractor.release();
            throw new Unreadable("cannot open: " + error.getMessage(), error);
        }
    }

    private static void release(MediaCodec decoder) {
        if (decoder == null) return;
        try {
            decoder.release();
        } catch (Exception ignored) {
            // Already gone.
        }
    }

    @Override
    public long durationUs() {
        return durationUs;
    }

    @Override
    public int width() {
        return rotation % 180 == 0 ? scaledWidth : scaledHeight;
    }

    @Override
    public int height() {
        return rotation % 180 == 0 ? scaledHeight : scaledWidth;
    }

    /**
     * Frames held back to put them in presentation order: not every decoder hands them over in
     * that order (the emulator's gives B-frames in decode order).
     */
    static final int REORDER = 16;

    @Override
    public void decode(long fromUs, long toUs, long minGapUs, Sink sink) throws IOException, InterruptedException {
        try {
            // Flushing a codec that has had no input yet leaves some decoders
            // (the emulator's, at least) never offering an input buffer again.
            if (used) codec.flush();
            used = true;
            extractor.seekTo(Math.max(0, fromUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            PriorityQueue<LumaFrame> waiting = new PriorityQueue<>(REORDER + 1, (a, b) -> Long.compare(a.timeUs, b.timeUs));
            long[] last = { Long.MIN_VALUE };
            boolean inputDone = false;
            // Reordered frames can arrive up to a GOP late, so read on a little past the end.
            // An open-ended range has toUs at Long.MAX_VALUE.
            long feedUntil = toUs > Long.MAX_VALUE - 1_000_000 ? Long.MAX_VALUE : toUs + 1_000_000;
            int pastEnd = 0;
            Stall stall = new Stall(SystemClock.uptimeMillis());
            while (true) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (stall.poll(SystemClock.uptimeMillis())) throw new Unreadable("decoder stalled");
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(5_000);
                    if (in >= 0) {
                        stall.progressed();
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        long time = extractor.getSampleTime();
                        if (size < 0 || time > feedUntil) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, time, 0);
                            extractor.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 5_000);
                if (out < 0) continue;
                stall.progressed();
                boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                long time = info.presentationTimeUs;
                if (info.size > 0 && time >= fromUs && time <= toUs) {
                    Image image = codec.getOutputImage(out);
                    if (image != null) {
                        waiting.add(toLuma(image, time));
                        image.close();
                    }
                }
                codec.releaseOutputBuffer(out, false);
                if (info.size > 0 && time > toUs) pastEnd++;
                // Once this many frames past the end have come out, nothing in range is still to come.
                boolean done = end || pastEnd >= REORDER;
                while (!waiting.isEmpty() && (done || waiting.size() > REORDER)) {
                    if (!emit(waiting.poll(), last, minGapUs, sink)) return;
                }
                if (done) return;
            }
        } catch (InterruptedException error) {
            throw error;
        } catch (IllegalStateException error) {
            throw new Unreadable("decode failed: " + error.getMessage(), error);
        }
    }

    /** Hand one frame on, unless it is out of order or too soon after the last. */
    private static boolean emit(LumaFrame frame, long[] last, long minGapUs, Sink sink) throws InterruptedException {
        if (last[0] != Long.MIN_VALUE && frame.timeUs - last[0] < minGapUs) return true;
        if (last[0] != Long.MIN_VALUE && frame.timeUs <= last[0]) return true;
        last[0] = frame.timeUs;
        return sink.frame(frame);
    }

    /** The Y plane, area-averaged down to the tracking size and turned upright. */
    private LumaFrame toLuma(Image image, long timeUs) {
        Image.Plane plane = image.getPlanes()[0];
        Rect crop = image.getCropRect();
        // 10-bit output (P010, e.g. HDR HEVC) keeps each sample in
        // two little-endian bytes, the value in the top ten bits: read the high
        // byte. An 8-bit Y plane always has a pixel stride of 1.
        boolean wide = image.getFormat() == ImageFormat.YCBCR_P010 || plane.getPixelStride() == 2;
        byte[] scaled = downscale(
            plane.getBuffer(),
            plane.getRowStride(),
            plane.getPixelStride(),
            wide ? 1 : 0,
            crop.left,
            crop.top,
            crop.right,
            crop.bottom,
            scaledWidth,
            scaledHeight
        );
        byte[] upright = rotate(scaled, scaledWidth, scaledHeight, rotation);
        if (!colour) return new LumaFrame(width(), height(), upright, timeUs);
        if (matrix == null) {
            matrix = ColorFrames.matrix(ColorFrames.Tags.of(codec.getOutputFormat()), fileTags, codedWidth, codedHeight);
        }
        int cw = LumaFrame.chromaWidth(scaledWidth);
        int ch = LumaFrame.chromaHeight(scaledHeight);
        Image.Plane[] planes = image.getPlanes();
        byte[][] uv = new byte[2][];
        for (int p = 0; p < 2; p++) {
            Image.Plane chroma = planes[p + 1];
            byte[] small = downscale(
                chroma.getBuffer(),
                chroma.getRowStride(),
                chroma.getPixelStride(),
                wide ? 1 : 0,
                crop.left / 2,
                crop.top / 2,
                (crop.right + 1) / 2,
                (crop.bottom + 1) / 2,
                cw,
                ch
            );
            uv[p] = rotate(small, cw, ch, rotation);
        }
        return new LumaFrame(width(), height(), upright, timeUs, uv[0], uv[1], matrix);
    }

    /**
     * Area-average the brightness inside {@code [left, right) × [top, bottom)} down to
     * {@code w × h}. A sample is the byte at {@code highByte} of its {@code pixelStride} bytes:
     * 0 for 8-bit, 1 for 16-bit little-endian samples.
     */
    static byte[] downscale(
        ByteBuffer y,
        int rowStride,
        int pixelStride,
        int highByte,
        int left,
        int top,
        int right,
        int bottom,
        int w,
        int h
    ) {
        byte[] scaled = new byte[w * h];
        float sx = (float) (right - left) / w;
        float sy = (float) (bottom - top) / h;
        int stepX = Math.max(1, (int) sx);
        int stepY = Math.max(1, (int) sy);
        int limit = y.limit();
        // Each source row is copied out whole: a get per sample on a direct buffer costs more than the averaging.
        int rowBytes = Math.max(0, (right - left - 1) * pixelStride + highByte + 1);
        byte[][] rows = new byte[stepY][rowBytes];
        int[] held = new int[stepY];
        ByteBuffer plane = y.duplicate();
        for (int oy = 0; oy < h; oy++) {
            int y0 = top + (int) (oy * sy);
            for (int dy = 0; dy < stepY; dy++) {
                long base = (long) Math.min(y0 + dy, bottom - 1) * rowStride + (long) left * pixelStride;
                held[dy] = base < 0 ? 0 : (int) Math.max(0, Math.min(rowBytes, limit - base));
                if (held[dy] > 0) {
                    plane.position((int) base);
                    plane.get(rows[dy], 0, held[dy]);
                }
            }
            for (int ox = 0; ox < w; ox++) {
                int x0 = (int) (ox * sx);
                int sum = 0;
                int n = 0;
                for (int dy = 0; dy < stepY; dy++) {
                    byte[] row = rows[dy];
                    for (int dx = 0; dx < stepX; dx++) {
                        int at = Math.min(x0 + dx, right - left - 1) * pixelStride + highByte;
                        if (at < held[dy]) {
                            sum += row[at] & 0xff;
                            n++;
                        }
                    }
                }
                scaled[oy * w + ox] = (byte) (n == 0 ? 0 : sum / n);
            }
        }
        return scaled;
    }

    /** Turn a {@code w × h} image clockwise by {@code degrees}, a multiple of 90. */
    static byte[] rotate(byte[] src, int w, int h, int degrees) {
        if (degrees == 0) return src;
        byte[] out = new byte[src.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                byte v = src[y * w + x];
                switch (degrees) {
                    case 90:
                        out[x * h + (h - 1 - y)] = v;
                        break;
                    case 180:
                        out[(h - 1 - y) * w + (w - 1 - x)] = v;
                        break;
                    default: // 270
                        out[(w - 1 - x) * h + y] = v;
                        break;
                }
            }
        }
        return out;
    }

    @Override
    public void close() {
        try {
            codec.stop();
        } catch (Exception ignored) {
            // Not started, or already stopped.
        }
        release(codec);
        extractor.release();
    }
}
