package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** Where a model runs: the GPU when it takes the model and runs it, else the CPU. And the benchmark's timing. */
public class AcceleratorsTest {

    private static class Fake implements ModelRunner {

        final boolean fails;
        boolean closed;
        int runs;

        Fake(boolean fails) {
            this.fails = fails;
        }

        @Override
        public List<YoloxLayout.Tensor> inputs() {
            return Collections.emptyList();
        }

        @Override
        public List<YoloxLayout.Tensor> outputs() {
            return Collections.emptyList();
        }

        @Override
        public void run(float[] input, float[] output) throws Exception {
            runs++;
            if (fails) throw new IllegalStateException("cannot run");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final Accelerators.Run ONCE = (runner) -> runner.run(new float[1], new float[1]);

    @Test
    public void aModelTheGpuTakesAndRunsStaysOnTheGpu() throws Exception {
        Fake gpu = new Fake(false);
        Accelerators.Chosen chosen = Accelerators.open(
            () -> gpu,
            () -> {
                throw new AssertionError("opened on the CPU");
            }
        );
        assertEquals("gpu", chosen.accelerator);
        Accelerators.Chosen settled = Accelerators.settle(
            chosen,
            () -> {
                throw new AssertionError("opened on the CPU");
            },
            ONCE
        );
        assertSame(chosen, settled);
        assertFalse(gpu.closed);
    }

    @Test
    public void aModelTheGpuRefusesRunsOnTheCpu() throws Exception {
        Fake cpu = new Fake(false);
        Accelerators.Chosen chosen = Accelerators.open(
            () -> {
                throw new IllegalArgumentException("unsupported op");
            },
            () -> cpu
        );
        assertEquals("cpu", chosen.accelerator);
        assertSame(cpu, chosen.runner);
    }

    @Test
    public void aMissingGpuLibraryIsARefusalToo() throws Exception {
        Fake cpu = new Fake(false);
        Accelerators.Chosen chosen = Accelerators.open(
            () -> {
                throw new UnsatisfiedLinkError("no libtensorflowlite_gpu_jni");
            },
            () -> cpu
        );
        assertEquals("cpu", chosen.accelerator);
    }

    @Test
    public void noGpuOpensOnTheCpu() throws Exception {
        Fake cpu = new Fake(false);
        assertEquals("cpu", Accelerators.open(null, () -> cpu).accelerator);
    }

    @Test
    public void aModelTheGpuCannotRunMovesToTheCpuAndClosesTheGpusRunner() throws Exception {
        Fake gpu = new Fake(true);
        Fake cpu = new Fake(false);
        Accelerators.Chosen settled = Accelerators.settle(new Accelerators.Chosen(gpu, "gpu"), () -> cpu, ONCE);
        assertEquals("cpu", settled.accelerator);
        assertSame(cpu, settled.runner);
        assertTrue(gpu.closed);
        assertEquals(1, cpu.runs);
    }

    @Test
    public void aFailureOnTheCpuIsThrownAndItsRunnerClosed() throws Exception {
        Fake cpu = new Fake(true);
        try {
            Accelerators.settle(
                new Accelerators.Chosen(cpu, "cpu"),
                () -> {
                    throw new AssertionError("opened again");
                },
                ONCE
            );
            fail();
        } catch (IllegalStateException failed) {
            assertTrue(cpu.closed);
        }
        Fake gpu = new Fake(true);
        Fake second = new Fake(true);
        try {
            Accelerators.settle(new Accelerators.Chosen(gpu, "gpu"), () -> second, ONCE);
            fail();
        } catch (IllegalStateException failed) {
            assertTrue(gpu.closed);
            assertTrue(second.closed);
        }
    }

    @Test
    public void anErrorOnTheFirstRunClosesTheRunnerAndIsThrown() throws Exception {
        for (String accelerator : new String[] { "gpu", "cpu" }) {
            Fake tooBig = new Fake(false) {
                @Override
                public void run(float[] input, float[] output) {
                    throw new OutOfMemoryError("no room");
                }
            };
            try {
                Accelerators.settle(
                    new Accelerators.Chosen(tooBig, accelerator),
                    () -> {
                        throw new AssertionError("opened again");
                    },
                    ONCE
                );
                fail();
            } catch (OutOfMemoryError thrown) {
                assertTrue(accelerator, tooBig.closed);
            }
        }
    }

    @Test
    public void theBenchmarkTimesOnlyTheTimedRunsAndTakesTheirMedian() throws Exception {
        Fake runner = new Fake(false);
        long[] ticks = { 0 };
        long[] lengths = { 5, 1, 9, 3, 7, 2, 8, 4, 6, 10 };
        int[] timed = { 0 };
        // Each timed run reads the clock twice; the second read is the run's length later.
        Benchmark.Clock clock = () -> {
            long now = ticks[0];
            if (timed[0] % 2 == 1) now += lengths[timed[0] / 2] * 1_000_000L;
            timed[0]++;
            ticks[0] = now;
            return now;
        };
        float[] input = new float[16];
        Benchmark result = Benchmark.run(runner, input, new float[1], Benchmark.WARM_UP_RUNS, Benchmark.RUNS, clock);
        assertEquals(13, runner.runs);
        assertEquals(10, result.runs);
        assertEquals(3, result.warmUpRuns);
        assertEquals(5.5, result.medianMs, 1e-9);
        float[] again = new float[16];
        Benchmark.generate(again);
        assertArrayEquals("the same input every call", input, again, 0f);
        for (float value : input) assertTrue(value >= 0 && value <= 255);
    }

    @Test
    public void theMedianOfAnOddCountIsTheMiddle() {
        assertEquals(3.0, Benchmark.median(new long[] { 9, 3, 1 }), 0);
        assertEquals(2.5, Benchmark.median(new long[] { 4, 1, 2, 3 }), 0);
    }
}
