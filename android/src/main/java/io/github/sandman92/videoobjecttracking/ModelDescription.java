package io.github.sandman92.videoobjecttracking;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * How the plugin reads a model: its output type, labels and input size, from the model's metadata
 * entry with the fields of {@code loadModel()}'s {@code description} option in their place.
 * {@code ModelDescription.swift} reads the same, and both run the cases in
 * {@code test-vectors/models.json}. Plain Java, so it runs under JUnit.
 */
final class ModelDescription {

    /** The output types the plugin decodes. */
    static final List<String> DECODED = Arrays.asList(YoloxLayout.TYPE);

    final String outputType;
    final String[] labels;
    final int inputWidth;
    final int inputHeight;

    ModelDescription(String outputType, String[] labels, int inputWidth, int inputHeight) {
        this.outputType = outputType;
        this.labels = labels;
        this.inputWidth = inputWidth;
        this.inputHeight = inputHeight;
    }

    /** Some fields or none, as the metadata or the option gives them. */
    static final class Fields {

        String outputType;
        String[] labels;
        Integer width;
        Integer height;
    }

    /**
     * The option's fields. A field of the wrong type is refused as {@code invalid-options}, since
     * the app wrote it.
     */
    static Fields given(Object value) throws Refusal {
        Fields fields = new Fields();
        if (value == null || value == JSONObject.NULL) return fields;
        if (!(value instanceof JSONObject)) throw invalid("description is not an object");
        JSONObject json = (JSONObject) value;
        Object type = present(json, "outputType");
        if (type != null) {
            if (!(type instanceof String) || ((String) type).isEmpty()) throw invalid("description.outputType is not a string");
            fields.outputType = (String) type;
        }
        Object labels = present(json, "labels");
        if (labels != null) {
            fields.labels = labels(labels);
            if (fields.labels == null) throw invalid("description.labels is not a list of strings with at least one");
        }
        Object size = present(json, "inputSize");
        if (size != null) {
            int[] read = size(size);
            if (read == null) throw invalid("description.inputSize is not a width and a height in whole pixels above 0");
            fields.width = read[0];
            fields.height = read[1];
        }
        return fields;
    }

    /** The metadata entry's fields. A field of the wrong type, or text that is not JSON, reads as missing. */
    static Fields metadata(String text) {
        Fields fields = new Fields();
        if (text == null) return fields;
        JSONObject json;
        try {
            json = new JSONObject(text);
        } catch (JSONException notJson) {
            return fields;
        }
        Object type = present(json, "outputType");
        if (type instanceof String && !((String) type).isEmpty()) fields.outputType = (String) type;
        Object labels = present(json, "labels");
        if (labels != null) fields.labels = labels(labels);
        Object size = present(json, "inputSize");
        int[] read = size == null ? null : size(size);
        if (read != null) {
            fields.width = read[0];
            fields.height = read[1];
        }
        return fields;
    }

    /**
     * The description to run the model by: the metadata's fields with the option's in their
     * place. Refused when a field is missing from both, or the plugin does not decode the type.
     */
    static ModelDescription resolve(Fields metadata, Fields given) throws Refusal {
        String type = given.outputType != null ? given.outputType : metadata.outputType;
        String[] labels = given.labels != null ? given.labels : metadata.labels;
        Integer width = given.width != null ? given.width : metadata.width;
        Integer height = given.height != null ? given.height : metadata.height;
        List<String> missing = new ArrayList<>();
        if (type == null) missing.add("outputType");
        if (labels == null) missing.add("labels");
        if (width == null || height == null) missing.add("inputSize");
        if (!missing.isEmpty()) {
            throw new Refusal(
                "missing-description",
                "The model's metadata does not give " + String.join(", ", missing) + ": pass them in description"
            );
        }
        if (!DECODED.contains(type)) {
            throw new Refusal(
                "unsupported-output-type",
                "The plugin decodes the output type " + String.join(", ", DECODED) + ", not " + type
            );
        }
        return new ModelDescription(type, labels, width, height);
    }

    /** The API's {@code LoadedDescription}. */
    JSONObject json() throws JSONException {
        return new JSONObject()
            .put("outputType", outputType)
            .put("labels", new JSONArray(Arrays.asList(labels)))
            .put("inputSize", new JSONObject().put("width", inputWidth).put("height", inputHeight));
    }

    private static Refusal invalid(String message) {
        return new Refusal("invalid-options", message);
    }

    private static Object present(JSONObject from, String key) {
        Object value = from.opt(key);
        return value == JSONObject.NULL ? null : value;
    }

    /** A list of strings with at least one, or null. */
    private static String[] labels(Object value) {
        if (!(value instanceof JSONArray)) return null;
        JSONArray list = (JSONArray) value;
        if (list.length() == 0) return null;
        String[] labels = new String[list.length()];
        for (int i = 0; i < list.length(); i++) {
            Object label = list.opt(i);
            if (!(label instanceof String)) return null;
            labels[i] = (String) label;
        }
        return labels;
    }

    /** {@code [width, height]} in whole pixels above 0, or null. */
    private static int[] size(Object value) {
        if (!(value instanceof JSONObject)) return null;
        JSONObject json = (JSONObject) value;
        Integer width = whole(json.opt("width"));
        Integer height = whole(json.opt("height"));
        return width == null || height == null ? null : new int[] { width, height };
    }

    private static Integer whole(Object value) {
        if (!(value instanceof Number)) return null;
        double number = ((Number) value).doubleValue();
        if (!(number >= 1) || number > 1 << 16 || number != Math.rint(number)) return null;
        return (int) number;
    }
}
