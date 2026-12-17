package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Arrays;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** What the plugin keeps on disk for its jobs. */
public class JobFilesTest {

    private static final String A = "6f1c0a2e-3d6b-4f0e-9a51-0c9d6f3a7b11";
    private static final String B = "0b7e5c9a-1f22-4c3d-8e44-5a6b7c8d9e0f";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private JobFiles files() {
        return new JobFiles(new File(folder.getRoot(), "jobs"));
    }

    @Test
    public void aPathIsKeptWholeAndLeavesNoPartFile() throws Exception {
        JobFiles files = files();
        assertNull(files.readPath(A));
        files.keepPath(A, "{\"rows\":[]}");
        assertEquals("{\"rows\":[]}", files.readPath(A));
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
    public void filesOfJobsNoLongerHeldAreRemoved() throws Exception {
        JobFiles files = files();
        files.keepPath(A, "{}");
        files.end(A, JobFiles.End.of(JobFiles.End.RELEASED));
        files.keepPath(B, "{}");
        files.end(B, JobFiles.End.of(JobFiles.End.CANCELLED));
        assertTrue(files.part(B).createNewFile());
        files.prune(Set.of(A));
        assertEquals("{}", files.readPath(A));
        assertEquals(JobFiles.End.RELEASED, files.ended(A).state);
        assertNull(files.readPath(B));
        assertNull(files.ended(B));
        String[] left = new File(folder.getRoot(), "jobs").list();
        Arrays.sort(left);
        assertEquals(Arrays.asList(A + ".end", A + ".json"), Arrays.asList(left));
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
