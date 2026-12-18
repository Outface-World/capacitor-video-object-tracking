package io.github.sandman92.videoobjecttracking;

import java.net.URI;
import java.util.Locale;
import org.json.JSONObject;

/**
 * A {@code loadModel()} call's options, checked before any file is opened. {@code LoadRequest}
 * in {@code ModelDescription.swift} makes the same checks, and both run the {@code requests} of
 * {@code test-vectors/models.json}.
 */
final class LoadRequest {

    /** An absolute path on the device, or null for a path inside the bundle. */
    final String file;
    /** A path inside the app's bundle (the APK's assets), or null for a file. */
    final String bundle;
    final ModelDescription.Fields given;

    private LoadRequest(String file, String bundle, ModelDescription.Fields given) {
        this.file = file;
        this.bundle = bundle;
        this.given = given;
    }

    static LoadRequest parse(JSONObject options) throws Refusal {
        Object value = options.opt("path");
        if (!(value instanceof String) || ((String) value).isEmpty()) throw new Refusal("invalid-options", "path is required");
        String path = (String) value;
        ModelDescription.Fields given = ModelDescription.given(options.opt("description"));
        int scheme = path.indexOf("://");
        if (scheme > 0) {
            if (!path.substring(0, scheme).toLowerCase(Locale.ROOT).equals("file")) {
                throw new Refusal("network-url", "path is a URL, not a file on the device");
            }
            String file;
            try {
                file = URI.create(path).getPath();
            } catch (IllegalArgumentException malformed) {
                throw new Refusal("invalid-options", "path is not a file URL: " + malformed.getMessage());
            }
            if (file == null || file.isEmpty()) throw new Refusal("invalid-options", "path is not a file URL");
            return new LoadRequest(file, null, given);
        }
        if (path.startsWith("/")) return new LoadRequest(path, null, given);
        return new LoadRequest(null, path, given);
    }
}
