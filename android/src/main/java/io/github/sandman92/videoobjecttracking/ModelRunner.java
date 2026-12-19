package io.github.sandman92.videoobjecttracking;

import java.util.List;

/** A loaded model that runs one input to one output: {@link LiteRtRunner} on a device, fakes under JUnit. */
interface ModelRunner extends AutoCloseable {
    List<YoloxLayout.Tensor> inputs();

    List<YoloxLayout.Tensor> outputs();

    /** Run the model once. {@code input} and {@code output} hold the first input's and the first output's floats. */
    void run(float[] input, float[] output) throws Exception;

    @Override
    void close();
}
