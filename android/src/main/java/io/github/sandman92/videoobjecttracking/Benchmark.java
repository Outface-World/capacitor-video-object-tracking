package io.github.sandman92.videoobjecttracking;

import java.util.Arrays;

/**
 * Times a model alone: warm-up runs first, untimed, then timed runs on the same generated input,
 * and the median of the timed. Plain Java, so it runs under JUnit.
 */
final class Benchmark {

    static final int WARM_UP_RUNS = 3;
    static final int RUNS = 10;

    interface Clock {
        long nanos();
    }

    final double medianMs;
    final int runs;
    final int warmUpRuns;

    private Benchmark(double medianMs, int runs, int warmUpRuns) {
        this.medianMs = medianMs;
        this.runs = runs;
        this.warmUpRuns = warmUpRuns;
    }

    /** Input values spread over the 0–255 the plugin feeds a model, the same on every call. */
    static void generate(float[] input) {
        for (int i = 0; i < input.length; i++) input[i] = (int) (((i * 2654435761L) >>> 24) & 0xff);
    }

    static Benchmark run(ModelRunner runner, float[] input, float[] output, int warmUpRuns, int runs, Clock clock) throws Exception {
        generate(input);
        for (int i = 0; i < warmUpRuns; i++) runner.run(input, output);
        long[] times = new long[runs];
        for (int i = 0; i < runs; i++) {
            long began = clock.nanos();
            runner.run(input, output);
            times[i] = clock.nanos() - began;
        }
        return new Benchmark(median(times) / 1e6, runs, warmUpRuns);
    }

    static double median(long[] values) {
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        int n = sorted.length;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    }
}
