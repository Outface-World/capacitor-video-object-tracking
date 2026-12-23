package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** What {@code track()} accepts and what it refuses, over the cases the iOS tests run too. */
public class TrackRequestTest {

    private static JSONObject vectors() throws Exception {
        File file = new File("../test-vectors/refusals.json");
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    private static String codeOf(JSONObject options, Double durationMs, int[] shown, JSONArray models) {
        try {
            TrackRequest.parse(
                options,
                (video) -> durationMs,
                (video) -> shown,
                (id) -> models != null && models.toString().contains("\"" + id + "\"")
            );
            return null;
        } catch (TrackRequest.Refusal refusal) {
            assertFalse("a refusal says why", refusal.getMessage().isEmpty());
            return refusal.code;
        }
    }

    @Test
    public void everySharedCaseIsAcceptedOrRefusedAsItSays() throws Exception {
        JSONArray cases = vectors().getJSONArray("cases");
        assertTrue(cases.length() > 20);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            Double duration = c.isNull("durationMs") ? null : c.getDouble("durationMs");
            String expected = c.isNull("code") ? null : c.getString("code");
            assertEquals(
                c.getString("name"),
                expected,
                codeOf(c.getJSONObject("options"), duration, Vectors.shownSize(c), c.optJSONArray("models"))
            );
        }
    }

    @Test
    public void aNetworkUrlIsRefusedWithoutOpeningIt() throws Exception {
        JSONObject options = new JSONObject(
            "{\"video\":\"https://example.com/a.mp4\",\"startTimeMs\":0," + "\"points\":[{\"x\":0.5,\"y\":0.5}]}"
        );
        try {
            TrackRequest.parse(options, (video) -> {
                throw new AssertionError("asked for the duration of " + video);
            });
            fail();
        } catch (TrackRequest.Refusal refusal) {
            assertEquals("network-url", refusal.code);
        }
    }

    @Test
    public void anAcceptedBoxIsReadInMicrosecondsAndCutToTheVideo() throws Exception {
        JSONObject options = new JSONObject(
            "{\"video\":\"/data/clip.mp4\",\"startTimeMs\":2000.5," +
                "\"range\":{\"startMs\":1000,\"endMs\":10050},\"stream\":true,\"notificationTitle\":\"Following\"," +
                "\"box\":{\"x\":0.25,\"y\":0.5,\"width\":0.125,\"height\":0.25}}"
        );
        TrackRequest request = TrackRequest.parse(options, (video) -> 10000.0);
        assertEquals("/data/clip.mp4", request.video);
        assertEquals(2_000_500, request.startTimeUs);
        assertEquals(1_000_000, request.rangeStartUs);
        assertEquals("a range within the rounding allowance ends with the video", 10_000_000, request.rangeEndUs);
        assertTrue(request.isBox);
        assertArrayEquals(new float[] { 0.25f, 0.5f, 0.125f, 0.25f }, request.coords, 0f);
        assertTrue(request.stream);
        assertEquals("Following", request.notificationTitle);
    }

    @Test
    public void pointsWithNoRangeTrackTheWholeVideo() throws Exception {
        JSONObject options = new JSONObject(
            "{\"video\":\"/data/clip.mp4\",\"startTimeMs\":0," + "\"points\":[{\"x\":0.1,\"y\":0.2},{\"x\":0.3,\"y\":0.4}]}"
        );
        TrackRequest request = TrackRequest.parse(options, (video) -> 10000.0);
        assertEquals(0, request.rangeStartUs);
        assertEquals(10_000_000, request.rangeEndUs);
        assertFalse(request.isBox);
        assertArrayEquals(new float[] { 0.1f, 0.2f, 0.3f, 0.4f }, request.coords, 0f);
        assertFalse(request.stream);
        assertNull(request.notificationTitle);
        // A file that cannot be opened has no end to cut the range to.
        assertEquals(Long.MAX_VALUE, TrackRequest.parse(options, (video) -> null).rangeEndUs);
    }

    @Test
    public void aSubjectIsTrackedByItsBoxAndKeepsItsLabel() throws Exception {
        JSONObject options = new JSONObject(
            "{\"video\":\"/data/clip.mp4\",\"startTimeMs\":0,\"subject\":{\"label\":\"chair\",\"confidence\":0.8," +
                "\"box\":{\"x\":0.25,\"y\":0.5,\"width\":0.125,\"height\":0.25}}}"
        );
        TrackRequest request = TrackRequest.parse(options, (video) -> 10000.0);
        assertTrue(request.isBox);
        assertArrayEquals(new float[] { 0.25f, 0.5f, 0.125f, 0.25f }, request.coords, 0f);
        assertEquals("chair", request.label);
        assertNull(
            TrackRequest.parse(
                new JSONObject(options.toString()).put("subject", JSONObject.NULL).put("box", options.getJSONObject("subject").get("box")),
                (video) -> 10000.0
            ).label
        );
    }

    @Test
    public void findAgainIsReadWithItsDefaults() throws Exception {
        JSONObject options = new JSONObject(
            "{\"video\":\"/data/clip.mp4\",\"startTimeMs\":0,\"box\":{\"x\":0.25,\"y\":0.5,\"width\":0.125,\"height\":0.25}," +
                "\"findAgain\":{\"modelId\":\"m1\"}}"
        );
        TrackRequest request = TrackRequest.parse(options, (video) -> 10000.0, (video) -> null, "m1"::equals);
        assertEquals("m1", request.findAgainModelId);
        assertEquals(FindAgain.DEFAULT_THRESHOLD, request.threshold, 0f);
        assertEquals(Long.MAX_VALUE, request.maxGapUs);
        options.getJSONObject("findAgain").put("threshold", 0.4).put("maxGapMs", 1500.5);
        request = TrackRequest.parse(options, (video) -> 10000.0, (video) -> null, "m1"::equals);
        assertEquals(0.4f, request.threshold, 1e-6f);
        assertEquals(1_500_500, request.maxGapUs);
        assertNull(TrackRequest.parse(options.put("findAgain", JSONObject.NULL), (video) -> 10000.0).findAgainModelId);
    }
}
