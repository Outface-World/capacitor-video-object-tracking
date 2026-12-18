package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** The start-frame checks' bookkeeping: what is handed on, and what is dropped. */
public class SeedChecksTest {

    private static final class Seen implements SeedChecks.Outcomes {

        final List<String> nothing = new ArrayList<>();
        final List<String> failed = new ArrayList<>();
        TrackRun.Failure failure;

        @Override
        public void nothingToFollow(String id, TrackRun.Failure failure) {
            nothing.add(id);
            this.failure = failure;
        }

        @Override
        public void checkFailed(String id, Exception error) {
            failed.add(id);
        }
    }

    private static final SeedChecks.Started NOT_STARTED = (id) -> false;

    private static TrackRun.Failure nothing(int point) {
        return new TrackRun.Failure(TrackRun.REASON_NOTHING, point, "Nothing to follow");
    }

    @Test
    public void nothingToFollowIsHandedOnWithItsPoint() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        TrackRun.Failure failure = nothing(2);
        checks.begin("a");
        checks.run("a", NOT_STARTED, () -> {
            throw failure;
        });
        assertEquals(List.of("a"), seen.nothing);
        assertSame(failure, seen.failure);
        assertEquals(0, checks.size());
    }

    @Test
    public void aFollowableStartFrameLeavesNothingBehind() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        checks.begin("a");
        checks.run("a", NOT_STARTED, () -> {});
        assertTrue(seen.nothing.isEmpty());
        assertTrue(seen.failed.isEmpty());
        assertEquals(0, checks.size());
    }

    @Test
    public void anyOtherFailureIsLeftForTheJob() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        checks.begin("a");
        checks.run("a", NOT_STARTED, () -> {
            throw new TrackRun.Failure(TrackRun.REASON_UNREADABLE, -1, "cannot open");
        });
        checks.begin("b");
        checks.run("b", NOT_STARTED, () -> {
            throw new java.io.IOException("decoder busy");
        });
        assertTrue(seen.nothing.isEmpty());
        assertEquals(List.of("a", "b"), seen.failed);
        assertEquals(0, checks.size());
    }

    @Test
    public void aJobAlreadyRunningChecksItsOwnStartFrame() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        boolean[] ran = { false };
        checks.begin("a");
        checks.run("a", (id) -> true, () -> ran[0] = true);
        assertEquals(false, ran[0]);
        assertEquals(0, checks.size());
    }

    @Test
    public void aCheckThatCannotTellWhetherTheJobStartedRunsAnyway() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        checks.begin("a");
        checks.run(
            "a",
            (id) -> {
                throw new IllegalStateException("no answer");
            },
            () -> {
                throw nothing(-1);
            }
        );
        assertEquals(List.of("a"), seen.failed);
        assertEquals(List.of("a"), seen.nothing);
    }

    @Test
    public void aCheckThatFinishesAfterItsJobWasCancelledSaysNothing() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        checks.begin("a");
        checks.run("a", NOT_STARTED, () -> {
            checks.forget("a");
            throw nothing(0);
        });
        assertTrue(seen.nothing.isEmpty());
        assertNull(seen.failure);
        assertEquals(0, checks.size());
    }

    @Test
    public void aCheckForAJobCancelledBeforeItRanDoesNotRun() {
        Seen seen = new Seen();
        SeedChecks checks = new SeedChecks(seen);
        boolean[] ran = { false };
        checks.begin("a");
        checks.forget("a");
        checks.run("a", NOT_STARTED, () -> ran[0] = true);
        assertEquals(false, ran[0]);
    }
}
