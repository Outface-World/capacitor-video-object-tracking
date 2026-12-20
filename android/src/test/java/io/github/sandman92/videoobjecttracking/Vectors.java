package io.github.sandman92.videoobjecttracking;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

/** The shared test vectors in {@code test-vectors/}, which the iOS tests run too. */
final class Vectors {

    private Vectors() {}

    static JSONObject read(String name) throws Exception {
        File file = new File("../test-vectors/" + name);
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    static String[] strings(org.json.JSONArray list) throws org.json.JSONException {
        String[] out = new String[list.length()];
        for (int i = 0; i < out.length; i++) out[i] = list.getString(i);
        return out;
    }

    /** A case's {@code shownSize}, {@code [width, height]}; null when absent or null. */
    static int[] shownSize(JSONObject c) throws org.json.JSONException {
        if (c.isNull("shownSize")) return null;
        org.json.JSONArray size = c.getJSONArray("shownSize");
        return new int[] { size.getInt(0), size.getInt(1) };
    }
}
