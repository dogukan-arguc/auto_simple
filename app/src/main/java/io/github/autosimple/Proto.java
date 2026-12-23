package io.github.autosimple;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The few protobuf wire features Android Auto needs, without the protobuf library. */
final class Proto {
    private byte[] data = new byte[64];
    private int size;

    /** Integers, enums and booleans. */
    Proto put(int field, long value) {
        varint((long) field << 3);
        varint(value);
        return this;
    }

    Proto put(int field, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return put(field, bytes, bytes.length);
    }

    Proto put(int field, Proto message) {
        return put(field, message.data, message.size);
    }

    private Proto put(int field, byte[] bytes, int length) {
        varint((long) field << 3 | 2);
        varint(length);
        if (size + length > data.length) data = Arrays.copyOf(data, (size + length) * 2);
        System.arraycopy(bytes, 0, data, size, length);
        size += length;
        return this;
    }

    private void varint(long value) {
        if (size + 10 > data.length) data = Arrays.copyOf(data, data.length * 2);
        while ((value & ~0x7FL) != 0) {
            data[size++] = (byte) (value & 0x7F | 0x80);
            value >>>= 7;
        }
        data[size++] = (byte) value;
    }

    int size() { return size; }

    void writeTo(ByteBuffer out) { out.put(data, 0, size); }

    /** Reads a top-level integer field from the rest of the buffer, without moving its position. */
    static long get(ByteBuffer message, int field, long missing) {
        ByteBuffer in = message.duplicate();
        while (in.hasRemaining()) {
            long tag = readVarint(in);
            int wireType = (int) tag & 7;
            if (wireType == 0) {
                long value = readVarint(in);
                if (tag >>> 3 == field) return value;
            } else {
                long skip = wireType == 1 ? 8 : wireType == 5 ? 4 : wireType == 2 ? readVarint(in) : -1;
                if (skip < 0 || skip > in.remaining()) return missing;
                in.position(in.position() + (int) skip);
            }
        }
        return missing;
    }

    private static long readVarint(ByteBuffer in) {
        long value = 0;
        for (int shift = 0; shift < 64 && in.hasRemaining(); shift += 7) {
            byte b = in.get();
            value |= (long) (b & 0x7F) << shift;
            if (b >= 0) break;
        }
        return value;
    }
}
