package com.mindb.backend.common;

import java.util.Objects;

/**
 * 共享原数组的可变字节视图，范围为 [start, end)。
 * get、set 和 slice 使用相对于当前视图起点的下标。
 */
public final class SubArray {
    public final byte[] raw;
    public final int start;
    public final int end;

    public SubArray(byte[] raw, int start, int end) {
        Objects.requireNonNull(raw, "原数组不能为空");
        Objects.checkFromToIndex(start, end, raw.length);
        this.raw = raw;
        this.start = start;
        this.end = end;
    }

    public int length() {
        return end - start;
    }

    public byte get(int index) {
        return raw[start + Objects.checkIndex(index, length())];
    }

    public void set(int index, byte value) {
        raw[start + Objects.checkIndex(index, length())] = value;
    }

    public SubArray slice(int from, int to) {
        Objects.checkFromToIndex(from, to, length());
        return new SubArray(raw, start + from, start + to);
    }
}
