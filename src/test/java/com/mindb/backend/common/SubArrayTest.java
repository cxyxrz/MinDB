package com.mindb.backend.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SubArrayTest {
    @Test
    void nestedSlicesSharePageBytesAndUseRelativeOffsets() {
        byte[] page = {10, 20, 30, 40, 50, 60};
        SubArray record = new SubArray(page, 1, 5);
        SubArray field = record.slice(1, 3);

        assertSame(page, field.raw);
        assertEquals(2, field.start);
        assertEquals(4, field.end);
        assertEquals(2, field.length());
        field.set(0, (byte) 80);
        assertEquals(80, record.get(1));
        page[3] = 90;
        assertEquals(90, field.get(1));
        assertArrayEquals(new byte[] {10, 20, 80, 90, 50, 60}, page);
    }

    @Test
    void rejectsAccessOutsideViewEvenWhenInsideArray() {
        byte[] page = new byte[10];
        SubArray record = new SubArray(page, 2, 6);
        assertThrows(IndexOutOfBoundsException.class, () -> record.get(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> record.set(4, (byte) 1));
        assertThrows(IndexOutOfBoundsException.class, () -> record.slice(1, 5));
        assertThrows(IndexOutOfBoundsException.class, () -> record.slice(2, 1));
        SubArray empty = record.slice(4, 4);
        assertEquals(0, empty.length());
        assertThrows(IndexOutOfBoundsException.class, () -> empty.get(0));
    }

    @Test
    void validatesInitialRange() {
        byte[] page = new byte[8];
        assertThrows(NullPointerException.class, () -> new SubArray(null, 0, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> new SubArray(page, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> new SubArray(page, 3, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> new SubArray(page, 0, 9));
        assertEquals(0, new SubArray(page, 8, 8).length());
    }
}
