package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** What the plugin keeps on disk for its jobs. */
public class JobFilesTest {

    private static final String A = "6f1c0a2e-3d6b-4f0e-9a51-0c9d6f3a7b11";
    private static final String B = "0b7e5c9a-1f22-4c3d-8e44-5a6b7c8d9e0f";
    private static final String C = "a3d2f1e0-9b8c-4d7e-8f60-1a2b3c4d5e6f";
    private static final String D = "ffffffff-0000-4111-8222-333333333333";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private JobFiles files() {
        return new JobFiles(new File(folder.getRoot(), "jobs"));
    }

    @Test
    public void aPathIsKeptWholeAndLeavesNoPartFile() throws Exception {
        JobFiles files = files();
        assertNull(files.readPath(A));
        assertFalse(files.hasPath(A));
        files.keepPath(A, "{\"rows\":[]}");
        assertTrue(files.hasPath(A));
        assertEquals("{\"rows\":[]}", files.readPath(A));
        assertFalse(files.part(A).exists());
    }

    @Test
    public void aPathThatCannotBeKeptLeavesNoPartFile() throws Exception {
        JobFiles files = files();
        // A folder with something in it where the path goes: the part file cannot take its place.
        assertTrue(new File(files.path(A), "in the way").mkdirs());
        try {
            files.keepPath(A, "{}");
            fail("kept a path over a folder");
        } catch (IOException notKept) {
            assertEquals("could not keep the path", notKept.getMessage());
        }
        assertFalse(files.part(A).exists());
    }

    @Test
    public void removingAPathRemovesItsPartFileToo() throws Exception {
        JobFiles files = files();
        files.keepPath(A, "{}");
        assertTrue(files.part(A).createNewFile());
        files.removePath(A);
        assertNull(files.readPath(A));
        assertFalse(files.part(A).exists());
    }

    @Test
    public void howAJobEndedIsReadBack() throws Exception {
        JobFiles files = files();
        assertNull(files.ended(A));
        files.end(A, JobFiles.End.of(JobFiles.End.CANCELLED));
        assertEquals(JobFiles.End.CANCELLED, files.ended(A).state);
        files.end(B, new JobFiles.End(JobFiles.End.FAILED, "nothing-to-follow", "Nothing to follow under point 2", 1));
        JobFiles.End failed = files.ended(B);
        assertEquals(JobFiles.End.FAILED, failed.state);
        assertEquals("nothing-to-follow", failed.reason);
        assertEquals("Nothing to follow under point 2", failed.message);
        assertEquals(1, failed.point);
        // Released after it ended: the later answer stands.
        files.end(B, JobFiles.End.of(JobFiles.End.RELEASED));
        assertEquals(JobFiles.End.RELEASED, files.ended(B).state);
    }

    @Test
    public void anEndedJobIsKeptUntilItIsReleasedAndNoLongerHeld() throws Exception {
        JobFiles files = files();
        // Done and failed: kept, though WorkManager holds neither any more.
        files.keepPath(A, "{}");
        files.end(B, new JobFiles.End(JobFiles.End.FAILED, "failed", "The system stopped the track 3 times", -1));
        // Released: its marker stays while the job is held, and goes with it.
        files.end(C, JobFiles.End.of(JobFiles.End.RELEASED));
        files.end(D, JobFiles.End.of(JobFiles.End.RELEASED));
        assertTrue(files.part(A).createNewFile());
        assertTrue(new File(folder.getRoot(), "jobs/stray").createNewFile());

        assertTrue(files.prune(Set.of(C)).isEmpty());

        assertTrue(files.hasPath(A));
        assertEquals("{}", files.readPath(A));
        assertEquals(JobFiles.End.FAILED, files.ended(B).state);
        assertEquals(JobFiles.End.RELEASED, files.ended(C).state);
        assertNull(files.ended(D));
        String[] left = new File(folder.getRoot(), "jobs").list();
        Arrays.sort(left);
        String[] kept = { A + ".json", B + ".end", C + ".end" };
        Arrays.sort(kept);
        assertEquals(Arrays.asList(kept), Arrays.asList(left));
    }

    @Test
    public void accessIsGivenUpWhenTheLastJobThatKeepsItForgetsIt() throws Exception {
        JobFiles files = files();
        String uri = "content://media/picker/0/video/12";
        assertFalse(files.accessNoted(uri));
        assertNull(files.forgetAccess(A));
        files.noteAccess(A, uri);
        files.noteAccess(B, uri);
        files.noteAccess(C, "content://media/picker/0/video/13");
        assertTrue(files.accessNoted(uri));
        assertNull("another job still reads the video", files.forgetAccess(A));
        assertEquals(uri, files.forgetAccess(B));
        assertFalse(files.accessNoted(uri));
        assertNull(files.forgetAccess(B));
    }

    @Test
    public void pruningGivesUpTheAccessOfJobsThatEndedOrAreNoLongerHeld() throws Exception {
        JobFiles files = files();
        // Running, held: kept.
        files.noteAccess(A, "content://videos/a");
        // Done, cancelled and dropped by WorkManager, each before its access was given up.
        files.noteAccess(B, "content://videos/b");
        files.keepPath(B, "{}");
        files.noteAccess(C, "content://videos/c");
        files.end(C, JobFiles.End.of(JobFiles.End.CANCELLED));
        files.noteAccess(D, "content://videos/d");

        List<String> free = files.prune(Set.of(A, B, C));

        Collections.sort(free);
        assertEquals(Arrays.asList("content://videos/b", "content://videos/c", "content://videos/d"), free);
        assertTrue(files.accessNoted("content://videos/a"));
        assertTrue(files.hasPath(B));
        assertEquals(JobFiles.End.CANCELLED, files.ended(C).state);
    }

    @Test
    public void aLabelIsKeptWhileItsJobIsAndGoesWithIt() throws Exception {
        JobFiles files = files();
        assertNull(files.label(A));
        // Running and held; done; failed; released and no longer held; dropped with nothing kept.
        files.noteLabel(A, "person");
        files.noteLabel(B, "chair");
        files.keepPath(B, "{}");
        files.noteLabel(C, "dog");
        files.end(C, new JobFiles.End(JobFiles.End.FAILED, "failed", "stopped", -1));
        files.noteLabel(D, "ball");
        files.end(D, JobFiles.End.of(JobFiles.End.RELEASED));
        String dropped = "12345678-1234-4234-8234-123456789abc";
        files.noteLabel(dropped, "cat");

        files.prune(Set.of(A));

        assertEquals("person", files.label(A));
        assertEquals("chair", files.label(B));
        assertEquals("dog", files.label(C));
        assertNull(files.label(D));
        assertNull(files.label(dropped));
        files.removeLabel(A);
        assertNull(files.label(A));
    }

    @Test
    public void onlyAnIdThePluginMintedNamesAFile() {
        assertTrue(JobFiles.isJobId(A));
        assertFalse(JobFiles.isJobId(null));
        assertFalse(JobFiles.isJobId(""));
        assertFalse(JobFiles.isJobId("../../databases/secrets"));
        assertFalse(JobFiles.isJobId(A + "/.."));
    }
}
