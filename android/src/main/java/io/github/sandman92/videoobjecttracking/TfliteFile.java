package io.github.sandman92.videoobjecttracking;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Reads a LiteRT model file's own metadata: the entries of the {@code metadata} list of its
 * {@code Model} table, each a name and a buffer. Only the few tables on that path are read, from
 * the flatbuffer's layout, so no schema library is needed. Plain Java, so it runs under JUnit.
 */
final class TfliteFile {

    /** The metadata entry the plugin reads its description from. */
    static final String ENTRY = "detector";

    private static final int MODEL_BUFFERS = 4;
    private static final int MODEL_METADATA = 6;
    private static final int METADATA_NAME = 0;
    private static final int METADATA_BUFFER = 1;
    private static final int BUFFER_DATA = 0;
    private static final int BUFFER_OFFSET = 1;
    private static final int BUFFER_SIZE = 2;

    private TfliteFile() {}

    /** Whether {@code model} is a LiteRT model: its file identifier is {@code TFL3}. */
    static boolean isModel(ByteBuffer model) {
        if (model.limit() < 8) return false;
        return model.get(4) == 'T' && model.get(5) == 'F' && model.get(6) == 'L' && model.get(7) == '3';
    }

    /** The text of the metadata entry named {@code name}, or null when there is none or it cannot be read. */
    static String metadata(ByteBuffer file, String name) {
        ByteBuffer model = file.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        try {
            int root = model.getInt(0);
            int entries = vector(model, root, MODEL_METADATA);
            int buffers = vector(model, root, MODEL_BUFFERS);
            if (entries < 0 || buffers < 0) return null;
            for (int i = 0; i < model.getInt(entries); i++) {
                int entry = table(model, entries + 4 + 4 * i);
                int nameAt = field(model, entry, METADATA_NAME);
                if (nameAt == 0 || !name.equals(string(model, nameAt + model.getInt(nameAt)))) continue;
                int bufferAt = field(model, entry, METADATA_BUFFER);
                long index = bufferAt == 0 ? 0 : model.getInt(bufferAt) & 0xffffffffL;
                if (index >= model.getInt(buffers)) return null;
                return text(model, table(model, buffers + 4 + 4 * (int) index));
            }
            return null;
        } catch (IndexOutOfBoundsException | IllegalArgumentException damaged) {
            return null;
        }
    }

    /** The bytes of a {@code Buffer} table as UTF-8: inline, or at an offset in the file for a large model. */
    private static String text(ByteBuffer model, int buffer) {
        int data = vector(model, buffer, BUFFER_DATA);
        if (data >= 0) return utf8(model, data + 4, model.getInt(data));
        int offsetAt = field(model, buffer, BUFFER_OFFSET);
        int sizeAt = field(model, buffer, BUFFER_SIZE);
        if (offsetAt == 0 || sizeAt == 0) return null;
        long offset = model.getLong(offsetAt);
        long size = model.getLong(sizeAt);
        if (offset <= 1 || size < 0 || offset + size > model.limit()) return null;
        return utf8(model, (int) offset, (int) size);
    }

    /** Where field {@code index} of the table at {@code table} is, or 0 when it is absent. */
    private static int field(ByteBuffer model, int table, int index) {
        int vtable = table - model.getInt(table);
        int size = model.getShort(vtable) & 0xffff;
        int slot = 4 + 2 * index;
        if (slot >= size) return 0;
        int offset = model.getShort(vtable + slot) & 0xffff;
        return offset == 0 ? 0 : table + offset;
    }

    /** The table an offset at {@code at} points to. */
    private static int table(ByteBuffer model, int at) {
        return at + model.getInt(at);
    }

    /** The vector field {@code index} of {@code table} points to (its length first), or -1 when it is absent. */
    private static int vector(ByteBuffer model, int table, int index) {
        int at = field(model, table, index);
        return at == 0 ? -1 : at + model.getInt(at);
    }

    private static String string(ByteBuffer model, int at) {
        return utf8(model, at + 4, model.getInt(at));
    }

    private static String utf8(ByteBuffer model, int from, int length) {
        // In long: a length near Integer.MAX_VALUE would wrap the sum negative and pass.
        if (length < 0 || from < 0 || (long) from + length > model.limit()) throw new IndexOutOfBoundsException();
        byte[] bytes = new byte[length];
        ByteBuffer slice = model.duplicate();
        slice.position(from);
        slice.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
