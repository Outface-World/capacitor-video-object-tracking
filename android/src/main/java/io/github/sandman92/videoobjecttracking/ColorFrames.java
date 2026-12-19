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
import java.nio.ByteBuffer;

/**
 * One frame of a video in colour, for {@code detect()}: the last frame shown at or before a time.
 * {@code docs/how-it-works.md} → "Detections".
 */
final class ColorFrames {

    /** How far past the time to read the samples' times: a frame shown before it can be stored after it. */
    private static final long REORDER_US = 1_000_000;

    /** A frame and the time it is shown. */
    static final class Frame {

        final Letterbox.Yuv yuv;
        final long timeUs;

        Frame(Letterbox.Yuv yuv, long timeUs) {
            this.yuv = yuv;
            this.timeUs = timeUs;
        }
    }

    private ColorFrames() {}

    /** The last frame shown at or before {@code timeUs}, or the first frame for a time before it. */
    static Frame at(Context context, String video, long timeUs) throws FrameReader.Unreadable, InterruptedException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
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
            if (format == null) throw new FrameReader.Unreadable("no video track");
            int rotation = format.containsKey(MediaFormat.KEY_ROTATION)
                ? ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                : 0;
            long target = shownAt(extractor, timeUs);
            if (target == Long.MIN_VALUE) throw new FrameReader.Unreadable("no frames");

            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();
            extractor.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            return decode(extractor, codec, format, target, rotation);
        } catch (FrameReader.Unreadable | InterruptedException error) {
            throw error;
        } catch (Exception error) {
            throw new FrameReader.Unreadable("cannot read the frame: " + error.getMessage(), error);
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                    // Not started.
                }
                codec.release();
            }
            extractor.release();
        }
    }

    /**
     * The presentation time of the last sample at or before {@code timeUs}, read from the samples'
     * times without decoding; the first sample's for a time before it.
     */
    private static long shownAt(MediaExtractor extractor, long timeUs) {
        extractor.seekTo(Math.max(0, timeUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        long best = Long.MIN_VALUE;
        long first = Long.MAX_VALUE;
        while (true) {
            long time = extractor.getSampleTime();
            if (time < 0 || time > timeUs + REORDER_US) break;
            if (time <= timeUs) best = Math.max(best, time);
            first = Math.min(first, time);
            if (!extractor.advance()) break;
        }
        return best != Long.MIN_VALUE ? best : first == Long.MAX_VALUE ? Long.MIN_VALUE : first;
    }

    private static Frame decode(MediaExtractor extractor, MediaCodec codec, MediaFormat format, long target, int rotation)
        throws FrameReader.Unreadable, InterruptedException
    {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        FrameSource.Stall stall = new FrameSource.Stall(SystemClock.uptimeMillis());
        while (true) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (stall.poll(SystemClock.uptimeMillis())) throw new FrameReader.Unreadable("decoder stalled");
            if (!inputDone) {
                int in = codec.dequeueInputBuffer(5_000);
                if (in >= 0) {
                    stall.progressed();
                    ByteBuffer buffer = codec.getInputBuffer(in);
                    int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                    long time = extractor.getSampleTime();
                    if (size < 0 || time > target + REORDER_US) {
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
            if (info.size > 0 && info.presentationTimeUs == target) {
                Image image = codec.getOutputImage(out);
                if (image == null) throw new FrameReader.Unreadable("the decoder gave no image");
                try {
                    return new Frame(copy(image, rotation, codec.getOutputFormat(), format), target);
                } finally {
                    image.close();
                    codec.releaseOutputBuffer(out, false);
                }
            }
            codec.releaseOutputBuffer(out, false);
            if (end) throw new FrameReader.Unreadable("the frame at " + target + " µs did not come out of the decoder");
        }
    }

    /** The image's planes inside its crop, copied out of the decoder's buffer. */
    private static Letterbox.Yuv copy(Image image, int rotation, MediaFormat output, MediaFormat input) {
        Rect crop = image.getCropRect();
        Image.Plane[] planes = image.getPlanes();
        // 10-bit output (P010) keeps each sample in two little-endian bytes, the value in the top ten bits.
        boolean wide = image.getFormat() == ImageFormat.YCBCR_P010 || planes[0].getPixelStride() == 2;
        int high = wide ? 1 : 0;
        int yPixel = planes[0].getPixelStride();
        int uvPixel = planes[1].getPixelStride();
        byte[] y = region(planes[0], crop.left * yPixel, crop.top, crop.width() * yPixel, crop.height());
        byte[] u = region(planes[1], (crop.left / 2) * uvPixel, crop.top / 2, ((crop.width() + 1) / 2) * uvPixel, (crop.height() + 1) / 2);
        byte[] v = region(planes[2], (crop.left / 2) * uvPixel, crop.top / 2, ((crop.width() + 1) / 2) * uvPixel, (crop.height() + 1) / 2);
        return new Letterbox.Yuv(
            crop.width(),
            crop.height(),
            y,
            crop.width() * yPixel,
            yPixel,
            u,
            v,
            ((crop.width() + 1) / 2) * uvPixel,
            uvPixel,
            high,
            rotation,
            matrix(output, input, crop.width(), crop.height())
        );
    }

    /** The colour tags of a format, null where it carries none. */
    static final class Tags {

        final Integer standard;
        final Integer range;

        Tags(Integer standard, Integer range) {
            this.standard = standard;
            this.range = range;
        }

        static Tags of(MediaFormat format) {
            return new Tags(
                format.containsKey(MediaFormat.KEY_COLOR_STANDARD) ? format.getInteger(MediaFormat.KEY_COLOR_STANDARD) : null,
                format.containsKey(MediaFormat.KEY_COLOR_RANGE) ? format.getInteger(MediaFormat.KEY_COLOR_RANGE) : null
            );
        }
    }

    private static Letterbox.Matrix matrix(MediaFormat output, MediaFormat input, int width, int height) {
        return matrix(Tags.of(output), Tags.of(input), width, height);
    }

    /**
     * The colour standard and range the decoder's output names, else the file's, else {@link
     * Letterbox.Matrix#of}'s guess. A tag the plugin does not know counts as no tag.
     */
    static Letterbox.Matrix matrix(Tags output, Tags input, int width, int height) {
        int standard = 0;
        Boolean full = null;
        for (Tags tags : new Tags[] { output, input }) {
            if (standard == 0 && tags.standard != null) standard = standard(tags.standard);
            if (full == null && tags.range != null) full = full(tags.range);
        }
        return Letterbox.Matrix.of(standard, full, width, height);
    }

    /** The {@link Letterbox.Matrix} standard for a {@code MediaFormat} colour standard, 0 for one it does not know. */
    static int standard(int value) {
        switch (value) {
            case MediaFormat.COLOR_STANDARD_BT709:
                return Letterbox.Matrix.BT709;
            case MediaFormat.COLOR_STANDARD_BT601_PAL:
            case MediaFormat.COLOR_STANDARD_BT601_NTSC:
                return Letterbox.Matrix.BT601;
            case MediaFormat.COLOR_STANDARD_BT2020:
                return Letterbox.Matrix.BT2020;
            default:
                return 0;
        }
    }

    /** True for full range, false for limited, null for a range it does not know. */
    static Boolean full(int range) {
        if (range == MediaFormat.COLOR_RANGE_FULL) return true;
        if (range == MediaFormat.COLOR_RANGE_LIMITED) return false;
        return null;
    }

    /** {@code rows} rows of {@code bytes} bytes from {@code (left, top)} of a plane, packed. */
    private static byte[] region(Image.Plane plane, int left, int top, int bytes, int rows) {
        ByteBuffer buffer = plane.getBuffer().duplicate();
        int stride = plane.getRowStride();
        byte[] packed = new byte[bytes * rows];
        for (int row = 0; row < rows; row++) {
            int from = (top + row) * stride + left;
            int length = Math.max(0, Math.min(bytes, buffer.limit() - from));
            if (length > 0) {
                buffer.position(from);
                buffer.get(packed, row * bytes, length);
            }
        }
        return packed;
    }
}
