package com.github._1c_syntax.bsl.context.platform;

import static com.github._1c_syntax.bsl.context.platform.FlatSchema.*;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Big-endian format: header, value-deduplicated UTF-8 pool, then implicit 1-based object IDs. */
final class FlatWire {
    private static final int MAGIC = 0x4253464C; // BSFL
    private static final int VERSION = 1;
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final int MAX_TEXT_BYTES = 16 * 1024 * 1024;
    static final int MAX_NODES = 2_000_000;
    static final int MAX_STRINGS = 1_000_000;
    static final int MAX_SLOTS = 16_000_000;
    static final int MAX_CONTAINER_SLOTS = 2_000_000;
    private static final int HEADER_BYTES = 7 * Integer.BYTES;

    record Node(int tag, int meta, int[] slots) {}

    record Image(int platform, int query, List<String> strings, Node[] nodes) {}

    private FlatWire() {}

    static Image read(Path path) throws IOException {
        long length = Files.size(path);
        if (length > MAX_BYTES) throw new IOException("Snapshot size limit exceeded");
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            var budget = new Budget(length);
            budget.take(HEADER_BYTES);
            if (in.readInt() != MAGIC) throw new IOException("Bad snapshot magic");
            if (in.readInt() != VERSION) throw new IOException("Unsupported snapshot version");
            if (in.readInt() != ID) throw new IOException("Unsupported snapshot schema");
            int platform = in.readInt();
            int query = in.readInt();
            int stringCount = limit(in.readInt(), MAX_STRINGS, "string count");
            int count = limit(in.readInt(), MAX_NODES, "node count");
            if (4L * stringCount + count > budget.left) throw new EOFException();
            if (platform <= 0 || platform > count || query <= 0 || query > count) {
                throw new IOException("Bad object ID in roots");
            }

            var strings = new ArrayList<String>(stringCount);
            var unique = new HashSet<String>();
            var decoder = StandardCharsets.UTF_8.newDecoder();
            for (int i = 0; i < stringCount; i++) {
                int size = limit(readInt(in, budget), MAX_TEXT_BYTES, "UTF-8 length");
                budget.take(size);
                var bytes = new byte[size];
                in.readFully(bytes);
                var value = decoder.decode(ByteBuffer.wrap(bytes)).toString();
                if (!unique.add(value)) throw new IOException("Duplicate UTF-8 pool value");
                strings.add(value);
            }

            var nodes = new Node[count + 1]; // zero is reserved for null
            for (int i = 1; i <= count; i++) {
                budget.take(1);
                int tag = in.readUnsignedByte();
                int meta = hasMeta(tag) ? readInt(in, budget) : 0;
                int slots = container(tag) ? readInt(in, budget) : fixedSlots(tag);
                if (container(tag)) limit(slots, MAX_CONTAINER_SLOTS, "container length");
                if (map(tag) && (slots & 1) != 0) throw new IOException("Odd map slot count");
                checkMeta(tag, meta, stringCount);
                budget.slots(slots);
                var values = new int[slots];
                for (int j = 0; j < slots; j++) {
                    int value = in.readInt();
                    if (ref(tag, j) && (value < 0 || value > count)) {
                        throw new IOException("Bad object ID in node " + i);
                    }
                    if (tag >= PLATFORM && shape(tag).fields()[j].getType() == boolean.class) {
                        limit(value, 1, "boolean field");
                    }
                    values[j] = value;
                }
                nodes[i] = new Node(tag, meta, values);
            }
            if (budget.left != 0 || in.read() != -1) throw new IOException("Extra snapshot bytes");
            if (nodes[platform].tag() != PLATFORM || nodes[query].tag() != QUERY) {
                throw new IOException("Wrong root object tags");
            }
            return new Image(platform, query, strings, nodes);
        } catch (EOFException ex) {
            throw new IOException("Truncated snapshot", ex);
        }
    }

    static void write(Path path, Image image) throws IOException {
        try (var out = new DataOutputStream(new BufferedOutputStream(
                Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)))) {
            var budget = new Budget(MAX_BYTES);
            budget.take(HEADER_BYTES);
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(ID);
            out.writeInt(image.platform());
            out.writeInt(image.query());
            out.writeInt(image.strings().size());
            out.writeInt(image.nodes().length - 1);
            var encoder = StandardCharsets.UTF_8.newEncoder();
            for (var value : image.strings()) {
                limit(value.length(), MAX_TEXT_BYTES, "text length");
                var bytes = encoder.encode(CharBuffer.wrap(value));
                int size = limit(bytes.remaining(), MAX_TEXT_BYTES, "UTF-8 length");
                budget.take(Integer.BYTES + (long) size);
                out.writeInt(size);
                out.write(bytes.array(), bytes.arrayOffset() + bytes.position(), size);
            }
            for (int i = 1; i < image.nodes().length; i++) {
                var node = image.nodes()[i];
                int tag = node.tag();
                boolean meta = hasMeta(tag);
                boolean container = container(tag);
                budget.take(1 + (meta ? Integer.BYTES : 0) + (container ? Integer.BYTES : 0));
                budget.slots(node.slots().length);
                out.writeByte(tag);
                if (meta) out.writeInt(node.meta());
                if (container) out.writeInt(node.slots().length);
                for (int value : node.slots()) out.writeInt(value);
            }
        } catch (EOFException ex) {
            throw new IOException("Snapshot size limit exceeded", ex);
        }
    }

    static int limit(int value, int max, String what) throws IOException {
        if (value < 0 || value > max) throw new IOException("Invalid " + what + ": " + value);
        return value;
    }

    private static boolean container(int tag) {
        return tag == ARRAY_LIST || tag == SYNCHRONIZED_LIST || tag == IMMUTABLE_LIST
                || tag == NULLABLE_IMMUTABLE_LIST || map(tag);
    }

    private static boolean map(int tag) {
        return tag == TREE_MAP || tag == LINKED_MAP || tag == IDENTITY_MAP;
    }

    private static boolean hasMeta(int tag) throws IOException {
        return tag == TEXT || tag == BOOLEAN || tag == TREE_MAP || tag == LINKED_MAP
                || tag >= PLATFORM && shape(tag).constants() != null;
    }

    private static int fixedSlots(int tag) throws IOException {
        if (tag == TEXT || tag == BOOLEAN || tag == EMPTY_LIST) return 0;
        return shape(tag).fields().length;
    }

    private static void checkMeta(int tag, int value, int strings) throws IOException {
        if (tag == TEXT) {
            limit(value, strings - 1, "string pool ID");
        } else if (tag == BOOLEAN || tag == TREE_MAP || tag == LINKED_MAP) {
            limit(value, 1, "node flag");
        } else if (tag >= PLATFORM && shape(tag).constants() != null) {
            limit(value, shape(tag).constants().length - 1, "enum ordinal");
        }
    }

    private static int readInt(DataInputStream in, Budget budget) throws IOException {
        budget.take(Integer.BYTES);
        return in.readInt();
    }

    private static final class Budget {
        private long left;
        private int slots;

        Budget(long left) {
            this.left = left;
        }

        void take(long bytes) throws EOFException {
            if (bytes > left) throw new EOFException();
            left -= bytes;
        }

        void slots(int count) throws IOException {
            slots = limit(slots + count, MAX_SLOTS, "total slot count");
            take(4L * count);
        }
    }
}
