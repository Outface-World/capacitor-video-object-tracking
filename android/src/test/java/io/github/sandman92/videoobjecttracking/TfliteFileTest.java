package io.github.sandman92.videoobjecttracking;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/** Reading the metadata entries of a LiteRT model file, from flatbuffers laid out by hand. */
public class TfliteFileTest {

    /**
     * Writes a flatbuffer forwards: every offset points later in the file, as a flatbuffer's
     * unsigned offsets must.
     */
    private static final class Writer {

        final ByteBuffer b = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);

        int here() {
            return b.position();
        }

        void align() {
            while (b.position() % 4 != 0) b.put((byte) 0);
        }

        /** A vtable for a table with {@code fields} slots, the given byte offsets in the table (0: absent). */
        int vtable(int tableSize, int... offsets) {
            align();
            int at = here();
            b.putShort((short) (4 + 2 * offsets.length));
            b.putShort((short) tableSize);
            for (int offset : offsets) b.putShort((short) offset);
            align();
            return at;
        }

        /** Starts a table using {@code vtable}, and leaves {@code size - 4} bytes of fields after it. */
        int table(int vtable, int size) {
            align();
            int at = here();
            b.putInt(at - vtable);
            for (int i = 4; i < size; i++) b.put((byte) 0);
            return at;
        }

        void pointAt(int slot, int target) {
            b.putInt(slot, target - slot);
        }

        int string(String text) {
            align();
            int at = here();
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            b.putInt(bytes.length);
            b.put(bytes);
            b.put((byte) 0);
            return at;
        }

        /** A vector of {@code count} offsets, to be pointed with {@link #pointAt}; returns its start. */
        int offsets(int count) {
            align();
            int at = here();
            b.putInt(count);
            for (int i = 0; i < count; i++) b.putInt(0);
            return at;
        }

        ByteBuffer done() {
            ByteBuffer out = b.duplicate();
            out.flip();
            return out.slice().order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    /**
     * A model with buffers {@code [empty, texts...]} and metadata entries {@code names[i] → buffer
     * indexes[i]}. With {@code outside}, each text sits after the flatbuffer, at an offset and size.
     */
    private static ByteBuffer model(String[] names, int[] indexes, String[] texts, boolean outside) {
        Writer w = new Writer();
        w.b.putInt(0);
        w.b.put("TFL3".getBytes(StandardCharsets.US_ASCII));
        // Model: fields 0..6, buffers (4) at +4, metadata (6) at +8.
        int modelVt = w.vtable(12, 0, 0, 0, 0, 4, 0, names == null ? 0 : 8);
        int model = w.table(modelVt, 12);
        w.pointAt(0, model);

        int buffers = w.offsets(texts.length + 1);
        w.pointAt(model + 4, buffers);
        int emptyVt = w.vtable(4);
        w.pointAt(buffers + 4, w.table(emptyVt, 4));
        int[] outsideSlots = new int[texts.length];
        for (int i = 0; i < texts.length; i++) {
            int buffer;
            if (outside) {
                int vt = w.vtable(20, 0, 4, 12);
                buffer = w.table(vt, 20);
                outsideSlots[i] = buffer;
            } else {
                int vt = w.vtable(8, 4);
                buffer = w.table(vt, 8);
                w.align();
                int data = w.here();
                byte[] bytes = texts[i].getBytes(StandardCharsets.UTF_8);
                w.b.putInt(bytes.length);
                w.b.put(bytes);
                w.pointAt(buffer + 4, data);
            }
            w.pointAt(buffers + 8 + 4 * i, buffer);
        }

        if (names != null) {
            int entries = w.offsets(names.length);
            w.pointAt(model + 8, entries);
            for (int i = 0; i < names.length; i++) {
                int vt = w.vtable(12, 4, 8);
                int entry = w.table(vt, 12);
                w.b.putInt(entry + 8, indexes[i]);
                w.pointAt(entry + 4, w.string(names[i]));
                w.pointAt(entries + 4 + 4 * i, entry);
            }
        }

        if (outside) {
            for (int i = 0; i < texts.length; i++) {
                w.align();
                int at = w.here();
                byte[] bytes = texts[i].getBytes(StandardCharsets.UTF_8);
                w.b.put(bytes);
                w.b.putLong(outsideSlots[i] + 4, at);
                w.b.putLong(outsideSlots[i] + 12, bytes.length);
            }
        }
        return w.done();
    }

    private static final String DESCRIPTION =
        "{\"outputType\":\"yolox\",\"labels\":[\"person\"],\"inputSize\":{\"width\":416,\"height\":416}}";

    @Test
    public void aModelIsKnownByItsFileIdentifier() {
        assertTrue(TfliteFile.isModel(model(null, null, new String[0], false)));
        assertFalse(TfliteFile.isModel(ByteBuffer.wrap("ftypisom00000000".getBytes(StandardCharsets.US_ASCII))));
        assertFalse(TfliteFile.isModel(ByteBuffer.wrap(new byte[] { 0, 0, 0, 0, 'T', 'F' })));
    }

    @Test
    public void theNamedEntryIsReadAmongOthers() {
        ByteBuffer file = model(
            new String[] { "min_runtime_version", TfliteFile.ENTRY },
            new int[] { 1, 2 },
            new String[] { "1.5.0", DESCRIPTION },
            false
        );
        assertEquals(DESCRIPTION, TfliteFile.metadata(file, TfliteFile.ENTRY));
        assertEquals("1.5.0", TfliteFile.metadata(file, "min_runtime_version"));
    }

    @Test
    public void anEntryStoredAfterTheFlatbufferIsRead() {
        ByteBuffer file = model(new String[] { TfliteFile.ENTRY }, new int[] { 1 }, new String[] { DESCRIPTION }, true);
        assertEquals(DESCRIPTION, TfliteFile.metadata(file, TfliteFile.ENTRY));
    }

    @Test
    public void noEntryOfTheNameIsNull() {
        ByteBuffer file = model(new String[] { "min_runtime_version" }, new int[] { 1 }, new String[] { "1.5.0" }, false);
        assertNull(TfliteFile.metadata(file, TfliteFile.ENTRY));
        assertNull(TfliteFile.metadata(model(null, null, new String[0], false), TfliteFile.ENTRY));
    }

    @Test
    public void anEntryNamingAMissingBufferIsNull() {
        ByteBuffer file = model(new String[] { TfliteFile.ENTRY }, new int[] { 7 }, new String[] { DESCRIPTION }, false);
        assertNull(TfliteFile.metadata(file, TfliteFile.ENTRY));
    }

    @Test
    public void aDamagedFileIsNullNotAnError() {
        ByteBuffer file = model(new String[] { TfliteFile.ENTRY }, new int[] { 1 }, new String[] { DESCRIPTION }, false);
        ByteBuffer cut = file.duplicate();
        cut.limit(60);
        assertNull(TfliteFile.metadata(cut.slice(), TfliteFile.ENTRY));
        ByteBuffer wild = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        wild.putInt(0, 0x7fffff00);
        assertNull(TfliteFile.metadata(wild, TfliteFile.ENTRY));
        assertNull(TfliteFile.metadata(ByteBuffer.allocate(2), TfliteFile.ENTRY));
    }

    /** Where the length written before {@code text}'s UTF-8 bytes is. */
    private static int lengthBefore(ByteBuffer file, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        search: for (int at = 0; at + 4 + bytes.length <= file.limit(); at++) {
            if (file.getInt(at) != bytes.length) continue;
            for (int i = 0; i < bytes.length; i++) if (file.get(at + 4 + i) != bytes[i]) continue search;
            return at;
        }
        throw new AssertionError("no " + text);
    }

    @Test
    public void aLengthPastTheEndOfTheFileIsNullNotAnError() {
        // Near Integer.MAX_VALUE, so its end wraps negative in int arithmetic.
        ByteBuffer name = model(new String[] { TfliteFile.ENTRY }, new int[] { 1 }, new String[] { DESCRIPTION }, false);
        name.putInt(lengthBefore(name, TfliteFile.ENTRY), 0x7ffffff0);
        assertNull(TfliteFile.metadata(name, TfliteFile.ENTRY));
        ByteBuffer text = model(new String[] { TfliteFile.ENTRY }, new int[] { 1 }, new String[] { DESCRIPTION }, false);
        text.putInt(lengthBefore(text, DESCRIPTION), 0x7ffffff0);
        assertNull(TfliteFile.metadata(text, TfliteFile.ENTRY));
    }
}
