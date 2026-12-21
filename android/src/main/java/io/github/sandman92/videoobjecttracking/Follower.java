package io.github.sandman92.videoobjecttracking;

/**
 * What {@link TrackRun} steps through the frames of one side of a track: the tracker on the
 * frames as decoded ({@link Flat}), or on flat views cut from an equirectangular frame
 * ({@link SphereFollower}). Plain Java, so it runs under JUnit.
 */
interface Follower {
    /** {@link SubjectTracker#nothingToFollow()} on the start frame. */
    int nothingToFollow();

    /** Move on to {@code frame}. Returns whether anything is still followed. */
    boolean step(LumaFrame frame);

    /** The row for the frame it is on, shown at {@code timeUs}. */
    TrackRow row(long timeUs);

    /** The tracker on the frames as decoded, its coordinates the frame's. */
    final class Flat implements Follower {

        private final SubjectTracker tracker;
        private final int width;
        private final int height;

        /** {@code coords} as {@link TrackRun} takes them, normalised to the frame. */
        Flat(LumaFrame seed, float[] coords, boolean isBox) {
            width = seed.width;
            height = seed.height;
            OpticalFlow.Pyramid pyramid = new OpticalFlow.Pyramid(seed);
            if (isBox) {
                // Pixel centres sit half a pixel in from the edges normalised coordinates count from.
                tracker = SubjectTracker.forBox(
                    pyramid,
                    coords[0] * width - 0.5f,
                    coords[1] * height - 0.5f,
                    coords[2] * width,
                    coords[3] * height
                );
            } else {
                float[] points = new float[coords.length];
                for (int i = 0; i < coords.length / 2; i++) {
                    points[2 * i] = coords[2 * i] * width - 0.5f;
                    points[2 * i + 1] = coords[2 * i + 1] * height - 0.5f;
                }
                tracker = SubjectTracker.forPoints(pyramid, points);
            }
        }

        @Override
        public int nothingToFollow() {
            return tracker.nothingToFollow();
        }

        @Override
        public boolean step(LumaFrame frame) {
            return tracker.step(new OpticalFlow.Pyramid(frame));
        }

        @Override
        public TrackRow row(long timeUs) {
            return TrackRow.of(tracker, timeUs, width, height);
        }
    }
}
