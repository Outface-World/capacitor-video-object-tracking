package io.github.sandman92.videoobjecttracking;

import java.util.Arrays;
import java.util.List;

/**
 * Whether a model's tensors fit YOLOX's layout for its description: one float32 image input,
 * channels last or first, and one float32 output of a row per anchor. {@code YoloxLayout.swift}
 * makes the same check, and both run the cases in {@code test-vectors/models.json}.
 * {@code docs/how-it-works.md} → "Models".
 */
final class YoloxLayout {

    static final String TYPE = "yolox";
    static final int[] STRIDES = { 8, 16, 32 };
    /** The box (4 values) and the objectness come before the label scores in each row. */
    static final int HEAD = 5;

    /** A tensor's element type ({@code float32}, {@code int8}, …) and shape. */
    static final class Tensor {

        final String type;
        final int[] shape;

        Tensor(String type, int[] shape) {
            this.type = type;
            this.shape = shape;
        }

        @Override
        public String toString() {
            return type + " " + shape(shape);
        }
    }

    /** The input's axes: {@code [1, 3, H, W]} when true, {@code [1, H, W, 3]} when false. */
    final boolean channelsFirst;
    final int width;
    final int height;
    /** Rows of the output: one per anchor of every stride. */
    final int anchors;
    final int labels;

    private YoloxLayout(boolean channelsFirst, int width, int height, int labels) {
        this.channelsFirst = channelsFirst;
        this.width = width;
        this.height = height;
        this.anchors = anchors(width, height);
        this.labels = labels;
    }

    static int anchors(int width, int height) {
        int count = 0;
        for (int stride : STRIDES) count += (width / stride) * (height / stride);
        return count;
    }

    /** The layout the tensors have, or {@code model-mismatch} saying what was expected and found. */
    static YoloxLayout check(ModelDescription description, List<Tensor> inputs, List<Tensor> outputs) throws Refusal {
        int w = description.inputWidth;
        int h = description.inputHeight;
        if (w % 32 != 0 || h % 32 != 0) {
            throw mismatch("yolox needs an input size that is a multiple of 32, not " + w + " × " + h);
        }
        if (inputs.size() != 1) throw mismatch("Expected one input, found " + inputs.size());
        if (outputs.size() != 1) throw mismatch("Expected one output, found " + outputs.size());
        Tensor input = inputs.get(0);
        int[] last = { 1, h, w, 3 };
        int[] first = { 1, 3, h, w };
        boolean isFloat = "float32".equals(input.type);
        if (!isFloat || !(Arrays.equals(input.shape, last) || Arrays.equals(input.shape, first))) {
            throw mismatch(
                "Expected one float32 input of " + shape(last) + " or " + shape(first) + " for " + w + " × " + h + ", found " + input
            );
        }
        YoloxLayout layout = new YoloxLayout(Arrays.equals(input.shape, first), w, h, description.labels.length);
        Tensor output = outputs.get(0);
        int[] rows = { 1, layout.anchors, HEAD + layout.labels };
        if (!"float32".equals(output.type) || !Arrays.equals(output.shape, rows)) {
            throw mismatch(
                "Expected one float32 output of " +
                    shape(rows) +
                    " for " +
                    layout.labels +
                    " labels at " +
                    w +
                    " × " +
                    h +
                    ", found " +
                    output
            );
        }
        return layout;
    }

    private static Refusal mismatch(String message) {
        return new Refusal("model-mismatch", message);
    }

    static String shape(int[] shape) {
        StringBuilder text = new StringBuilder("[");
        for (int i = 0; i < shape.length; i++) {
            if (i > 0) text.append(", ");
            text.append(shape[i]);
        }
        return text.append(']').toString();
    }
}
