package io.github.sandman92.videoobjecttracking;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.File;
import java.nio.ByteBuffer;

/** Writes a {@link KnownMotion} scene to an H.264 file, as the plugin's callers hand it one. */
final class SceneVideo {

    private static final long WAIT_US = 10_000;

    private SceneVideo() {}

    /**
     * {@code turned}: store the scene on its side with a quarter-turn rotation, as a phone held
     * upright records, so the file is shown as the scene.
     */
    static File write(File out, KnownMotion scene, boolean turned) throws Exception {
        int width = turned ? scene.height : scene.width;
        int height = turned ? scene.width : scene.height;
        //noinspection ResultOfMethodCallIgnored
        out.getParentFile().mkdirs();
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, (int) Math.round(scene.fps));
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaMuxer muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            if (turned) muxer.setOrientationHint(90);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1;
            int next = 0;
            boolean ended = false;
            long until = System.currentTimeMillis() + 120_000;
            while (!ended) {
                if (System.currentTimeMillis() > until) throw new IllegalStateException("the encoder stalled");
                if (next <= scene.frames) {
                    int in = codec.dequeueInputBuffer(WAIT_US);
                    if (in >= 0) {
                        if (next == scene.frames) {
                            codec.queueInputBuffer(in, 0, 0, scene.timeUs(next), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        } else {
                            Image image = codec.getInputImage(in);
                            if (image == null) throw new IllegalStateException("the encoder gives no input image");
                            fill(image, scene.luma(next), scene.width, turned);
                            codec.queueInputBuffer(in, 0, (width * height * 3) / 2, scene.timeUs(next), 0);
                        }
                        next++;
                    }
                }
                int index = codec.dequeueOutputBuffer(info, WAIT_US);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                } else if (index >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(index);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (data != null && info.size > 0 && !config && track >= 0) muxer.writeSampleData(track, data, info);
                    ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(index, false);
                }
            }
            muxer.stop();
        } finally {
            codec.release();
            muxer.release();
        }
        return out;
    }

    /** {@code luma} ({@code shownWidth} wide, as shown) into the encoder's frame, with no colour. */
    private static void fill(Image image, byte[] luma, int shownWidth, boolean turned) {
        int w = image.getWidth();
        int h = image.getHeight();
        Image.Plane y = image.getPlanes()[0];
        ByteBuffer yBuffer = y.getBuffer();
        byte[] row = new byte[w];
        for (int r = 0; r < h; r++) {
            for (int c = 0; c < w; c++) {
                // Turned: the stored frame is the shown one a quarter turn anticlockwise.
                row[c] = turned ? luma[c * shownWidth + (shownWidth - 1 - r)] : luma[r * shownWidth + c];
            }
            if (y.getPixelStride() == 1) {
                yBuffer.position(r * y.getRowStride());
                yBuffer.put(row, 0, w);
            } else {
                for (int c = 0; c < w; c++) yBuffer.put(r * y.getRowStride() + c * y.getPixelStride(), row[c]);
            }
        }
        for (int p = 1; p <= 2; p++) {
            Image.Plane plane = image.getPlanes()[p];
            ByteBuffer buffer = plane.getBuffer();
            for (int r = 0; r < h / 2; r++) {
                for (int c = 0; c < w / 2; c++) {
                    int at = r * plane.getRowStride() + c * plane.getPixelStride();
                    if (at < buffer.limit()) buffer.put(at, (byte) 128);
                }
            }
        }
    }
}
