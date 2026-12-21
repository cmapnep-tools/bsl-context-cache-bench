package com.github._1c_syntax.bsl.context.platform;

import com.github._1c_syntax.bsl.context.api.ContextName;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/** Framing and bounded wire primitives for the closed prelink format. */
final class PrelinkSnapshotWire {
    // Header (big endian): "BSLC", semantic version, flags byte, payload size, CRC32.
    // CRC32 covers payload followed by the flags byte; it detects corruption, not authenticity.
    private static final int MAGIC = 0x42534c43;
    // Bump when the wire schema or incompatible parse/bind semantics change.
    private static final int VERSION = 2;
    private static final int HAS_EN = 1;
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_STRING_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ITEMS = 1_000_000;

    private PrelinkSnapshotWire() {
    }

    static void write(OutputStream destination, boolean hasEn, PayloadWriter encode) throws IOException {
        var buffer = new BoundedBuffer();
        var crc = new CRC32();
        encode.write(new Out(new CheckedOutputStream(buffer, crc)));
        int flags = hasEn ? HAS_EN : 0;
        crc.update(flags);

        var out = new DataOutputStream(destination);
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeByte(flags);
        out.writeInt(buffer.bytes.size());
        out.writeInt((int) crc.getValue());
        buffer.bytes.writeTo(out);
    }

    static <T> T read(InputStream source, Decoder<T> decode) throws IOException {
        var input = new DataInputStream(source);
        if (input.readInt() != MAGIC) {
            throw new IOException("Invalid snapshot magic");
        }
        if (input.readInt() != VERSION) {
            throw new IOException("Unsupported snapshot version");
        }
        int flags = input.readUnsignedByte();
        if ((flags & ~HAS_EN) != 0) {
            throw new IOException("Unknown snapshot flags");
        }
        boolean hasEn = (flags & HAS_EN) != 0;
        int size = input.readInt();
        // Two lists per locale and one separate query element list.
        if (size < (hasEn ? 5 : 3) * Integer.BYTES || size > MAX_BYTES) {
            throw new IOException("Invalid snapshot payload size");
        }
        int expectedCrc = input.readInt();
        byte[] payload = input.readNBytes(size);
        if (payload.length != size) {
            throw new EOFException("Truncated snapshot payload");
        }
        var crc = new CRC32();
        crc.update(payload);
        crc.update(flags);
        if ((int) crc.getValue() != expectedCrc) {
            throw new IOException("Snapshot checksum mismatch");
        }
        if (input.read() != -1) {
            throw new IOException("Unexpected bytes after snapshot");
        }

        var in = new In(payload, hasEn);
        var result = decode.read(in);
        if (in.remaining() != 0) {
            throw new IOException("Unexpected bytes inside snapshot payload");
        }
        return result;
    }

    @FunctionalInterface
    interface PayloadWriter {
        void write(Out out) throws IOException;
    }

    @FunctionalInterface
    interface Decoder<T> {
        T read(In in) throws IOException;
    }

    @FunctionalInterface
    interface ItemWriter<T> {
        void write(Out out, T value) throws IOException;
    }

    static final class Out {
        private final DataOutputStream data;
        private final CharsetEncoder utf8 = StandardCharsets.UTF_8.newEncoder();
        private int remainingItems = MAX_ITEMS;

        private Out(OutputStream stream) {
            data = new DataOutputStream(stream);
        }

        void number(int value) throws IOException {
            data.writeInt(value);
        }

        void tag(int value) throws IOException {
            data.writeByte(value);
        }

        void flag(boolean value) throws IOException {
            data.writeBoolean(value);
        }

        <T> void choice(T value, List<T> choices) throws IOException {
            int tag = value == null ? -1 : choices.indexOf(value);
            if (tag < 0) {
                throw new IOException("Unsupported snapshot value: " + value);
            }
            tag(tag);
        }

        void text(String value) throws IOException {
            if (value.isEmpty()) {
                number(0);
                return;
            }
            if (value.length() > MAX_STRING_BYTES) {
                throw new IOException("Snapshot string is too long");
            }
            var bytes = utf8.encode(CharBuffer.wrap(value));
            int size = bytes.remaining();
            if (size > MAX_STRING_BYTES) {
                throw new IOException("Snapshot string is too long");
            }
            number(size);
            data.write(bytes.array(), bytes.arrayOffset() + bytes.position(), size);
        }

        void optionalText(String value) throws IOException {
            flag(value != null);
            if (value != null) {
                text(value);
            }
        }

        void name(ContextName value) throws IOException {
            text(value.getName());
            text(value.getAlias());
        }

        void optionalName(ContextName value) throws IOException {
            flag(value != null);
            if (value != null) {
                name(value);
            }
        }

        void texts(List<String> values) throws IOException {
            list(values, Out::text);
        }

        <T> void list(List<T> values, ItemWriter<? super T> writer) throws IOException {
            count(values.size());
            for (var value : values) {
                writer.write(this, value);
            }
        }

        void textMap(Map<String, String> values) throws IOException {
            count(values.size());
            for (var entry : values.entrySet()) {
                text(entry.getKey());
                text(entry.getValue());
            }
        }

        private void count(int count) throws IOException {
            if (count < 0 || count > remainingItems) {
                throw new IOException("Snapshot item limit exceeded");
            }
            remainingItems -= count;
            number(count);
        }
    }

    static final class In {
        private final byte[] bytes;
        private final ByteArrayInputStream payload;
        private final DataInputStream data;
        private final boolean hasEn;
        private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
        private int remainingItems = MAX_ITEMS;

        private In(byte[] payload, boolean hasEn) {
            this.bytes = payload;
            this.payload = new ByteArrayInputStream(payload);
            this.data = new DataInputStream(this.payload);
            this.hasEn = hasEn;
        }

        boolean hasEn() {
            return hasEn;
        }

        int number() throws IOException {
            return data.readInt();
        }

        int tag() throws IOException {
            return data.readUnsignedByte();
        }

        boolean flag() throws IOException {
            return switch (tag()) {
                case 0 -> false;
                case 1 -> true;
                default -> throw new IOException("Invalid snapshot boolean");
            };
        }

        <T> T choice(List<T> choices) throws IOException {
            int tag = tag();
            if (tag >= choices.size()) {
                throw new IOException("Invalid snapshot enum tag: " + tag);
            }
            return choices.get(tag);
        }

        String text() throws IOException {
            int size = number();
            if (size < 0 || size > MAX_STRING_BYTES || size > remaining()) {
                throw new IOException("Invalid snapshot string size");
            }
            if (size == 0) {
                return "";
            }
            int offset = bytes.length - remaining();
            var value = utf8.decode(ByteBuffer.wrap(bytes, offset, size)).toString();
            payload.skip(size);
            return value;
        }

        String optionalText() throws IOException {
            return flag() ? text() : null;
        }

        ContextName name() throws IOException {
            return new ContextName(text(), text());
        }

        ContextName optionalName() throws IOException {
            return flag() ? name() : null;
        }

        List<String> texts() throws IOException {
            return list(Integer.BYTES, In::text);
        }

        <T> List<T> list(Decoder<T> reader) throws IOException {
            return list(1, reader);
        }

        <T> List<T> list(int minItemBytes, Decoder<T> reader) throws IOException {
            int count = count(minItemBytes);
            return count == 0 ? List.of() : readItems(count, reader);
        }

        <T> List<T> mutableList(Decoder<T> reader) throws IOException {
            return readItems(count(1), reader);
        }

        private <T> List<T> readItems(int count, Decoder<T> reader) throws IOException {
            var result = new ArrayList<T>(Math.min(count, 256));
            for (int i = 0; i < count; i++) {
                result.add(reader.read(this));
            }
            return result;
        }

        Map<String, String> textMap() throws IOException {
            int count = count(2 * Integer.BYTES);
            var result = new LinkedHashMap<String, String>();
            for (int i = 0; i < count; i++) {
                if (result.putIfAbsent(text(), text()) != null) {
                    throw new IOException("Duplicate snapshot map key");
                }
            }
            return result;
        }

        private int count(int minItemBytes) throws IOException {
            int count = number();
            if (count < 0 || count > remainingItems || count > remaining() / minItemBytes) {
                throw new IOException("Invalid snapshot item count");
            }
            remainingItems -= count;
            return count;
        }

        private int remaining() {
            return payload.available();
        }
    }

    private static final class BoundedBuffer extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override
        public void write(int value) throws IOException {
            reserve(1);
            bytes.write(value);
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            reserve(length);
            bytes.write(buffer, offset, length);
        }

        private void reserve(int length) throws IOException {
            if (length > MAX_BYTES - bytes.size()) {
                throw new IOException("Snapshot payload is too large");
            }
        }
    }
}
