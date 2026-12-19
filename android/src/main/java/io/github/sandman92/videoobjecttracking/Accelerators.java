package io.github.sandman92.videoobjecttracking;

import android.util.Log;

/**
 * Where a model runs on Android: the GPU where its delegate takes the model and runs it, else the
 * CPU. Plain Java, so it runs under JUnit with fake runners. {@code docs/how-it-works.md} →
 * "Models".
 */
final class Accelerators {

    static final String GPU = "gpu";
    static final String CPU = "cpu";

    interface Opener {
        ModelRunner open() throws Exception;
    }

    interface Run {
        void run(ModelRunner runner) throws Exception;
    }

    /** A runner and what runs it. */
    static final class Chosen {

        final ModelRunner runner;
        final String accelerator;

        Chosen(ModelRunner runner, String accelerator) {
            this.runner = runner;
            this.accelerator = accelerator;
        }
    }

    private Accelerators() {}

    /** Open the model on the GPU, when {@code gpu} is not null and takes it, else on the CPU. */
    static Chosen open(Opener gpu, Opener cpu) throws Exception {
        if (gpu != null) {
            try {
                return new Chosen(gpu.open(), GPU);
            } catch (Exception | LinkageError refused) {
                log("the GPU refused the model; it runs on the CPU", refused);
            }
        }
        return new Chosen(cpu.open(), CPU);
    }

    /**
     * Run the model once. Where it runs on the GPU and the run fails, the GPU's runner is closed and
     * the model runs on the CPU from then on. A failure on the CPU, or an Error on either, closes the
     * runner and is thrown.
     */
    static Chosen settle(Chosen chosen, Opener cpu, Run first) throws Exception {
        try {
            first.run(chosen.runner);
            return chosen;
        } catch (Exception | Error refused) {
            chosen.runner.close();
            if (refused instanceof Error || !GPU.equals(chosen.accelerator)) throw refused;
            log("the GPU could not run the model; it runs on the CPU", refused);
        }
        Chosen onCpu = new Chosen(cpu.open(), CPU);
        try {
            first.run(onCpu.runner);
        } catch (Exception | Error failed) {
            onCpu.runner.close();
            throw failed;
        }
        return onCpu;
    }

    private static void log(String message, Throwable cause) {
        Log.w(TrackWorker.TAG, message, cause);
    }
}
