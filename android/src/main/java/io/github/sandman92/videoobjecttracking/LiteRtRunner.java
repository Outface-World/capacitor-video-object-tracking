package io.github.sandman92.videoobjecttracking;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.gpu.CompatibilityList;
import org.tensorflow.lite.gpu.GpuDelegate;

/**
 * A LiteRT model on the GPU delegate or the CPU. The GPU delegate is bound to the thread that
 * made it, so a runner is opened, run and closed on one thread ({@link Models}).
 */
final class LiteRtRunner implements ModelRunner {

    private final Interpreter interpreter;
    private final GpuDelegate delegate;
    private final ByteBuffer in;
    private final ByteBuffer out;
    private final FloatBuffer inFloats;
    private final FloatBuffer outFloats;

    private LiteRtRunner(Interpreter interpreter, GpuDelegate delegate) {
        this.interpreter = interpreter;
        this.delegate = delegate;
        in = ByteBuffer.allocateDirect(interpreter.getInputTensor(0).numBytes()).order(ByteOrder.nativeOrder());
        out = ByteBuffer.allocateDirect(interpreter.getOutputTensor(0).numBytes()).order(ByteOrder.nativeOrder());
        inFloats = in.asFloatBuffer();
        outFloats = out.asFloatBuffer();
    }

    /** Whether this device's GPU can take a model, by LiteRT's own list; false where it cannot say. */
    static boolean gpuOffered() {
        try (CompatibilityList list = new CompatibilityList()) {
            return list.isDelegateSupportedOnThisDevice();
        } catch (Exception | LinkageError unknown) {
            return false;
        }
    }

    /** {@code model} stays untouched while the runner is open: LiteRT reads it in place. */
    static ModelRunner onGpu(ByteBuffer model) {
        GpuDelegate delegate;
        try (CompatibilityList list = new CompatibilityList()) {
            delegate = new GpuDelegate(list.getBestOptionsForThisDevice());
        }
        try {
            return open(new Interpreter(model, new Interpreter.Options().addDelegate(delegate)), delegate);
        } catch (RuntimeException | Error refused) {
            delegate.close();
            throw refused;
        }
    }

    static ModelRunner onCpu(ByteBuffer model) {
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        return open(new Interpreter(model, new Interpreter.Options().setNumThreads(threads)), null);
    }

    /** The runner for an open interpreter, which is closed when the runner cannot be made. */
    private static LiteRtRunner open(Interpreter interpreter, GpuDelegate delegate) {
        try {
            return new LiteRtRunner(interpreter, delegate);
        } catch (RuntimeException | Error failed) {
            interpreter.close();
            throw failed;
        }
    }

    private static List<YoloxLayout.Tensor> describe(Tensor[] tensors) {
        List<YoloxLayout.Tensor> list = new ArrayList<>(tensors.length);
        for (Tensor tensor : tensors) {
            list.add(new YoloxLayout.Tensor(tensor.dataType().name().toLowerCase(Locale.ROOT), tensor.shape()));
        }
        return list;
    }

    @Override
    public List<YoloxLayout.Tensor> inputs() {
        Tensor[] tensors = new Tensor[interpreter.getInputTensorCount()];
        for (int i = 0; i < tensors.length; i++) tensors[i] = interpreter.getInputTensor(i);
        return describe(tensors);
    }

    @Override
    public List<YoloxLayout.Tensor> outputs() {
        Tensor[] tensors = new Tensor[interpreter.getOutputTensorCount()];
        for (int i = 0; i < tensors.length; i++) tensors[i] = interpreter.getOutputTensor(i);
        return describe(tensors);
    }

    @Override
    public void run(float[] input, float[] output) {
        inFloats.clear();
        inFloats.put(input);
        in.rewind();
        out.rewind();
        interpreter.run(in, out);
        outFloats.clear();
        outFloats.get(output);
    }

    @Override
    public void close() {
        interpreter.close();
        if (delegate != null) delegate.close();
    }
}
