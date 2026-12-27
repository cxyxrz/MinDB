package com.mindb.backend.dm.page;

import com.mindb.backend.common.SubArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PageTest {
    @TempDir
    Path directory;

    @Test
    void writesOnlyTheSelectedBytesAndReturnsIndependentSnapshots() throws IOException {
        Path path = directory.resolve("data.db");
        try (PageCache cache = PageCache.create(path, 1);
             Page page = cache.getPage(cache.newPage())) {
            byte[] source = {10, 20, 30, 40};
            page.write(Page.SIZE - 2, new SubArray(source, 1, 3));
            source[1] = 99;
            byte[] snapshot = page.read(Page.SIZE - 3, 3);
            assertArrayEquals(new byte[] {0, 20, 30}, snapshot);
            snapshot[1] = 42;
            assertArrayEquals(new byte[] {20, 30}, page.read(Page.SIZE - 2, 2));
            assertTrue(page.isDirty());
        }
        byte[] bytes = Files.readAllBytes(path);
        assertEquals(20, bytes[8190]);
        assertEquals(30, bytes[8191]);
    }

    @Test
    void invalidOrEmptyWritesLeaveThePageClean() throws IOException {
        try (PageCache cache = PageCache.create(directory.resolve("data.db"), 1);
             Page page = cache.getPage(cache.newPage())) {
            assertThrows(IndexOutOfBoundsException.class, () -> page.read(-1, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> page.read(1, Integer.MAX_VALUE));
            assertThrows(IndexOutOfBoundsException.class, () -> page.write(Page.SIZE - 1, new byte[2]));
            page.write(Page.SIZE, new byte[0]);
            assertEquals(0, page.read(Page.SIZE, 0).length);
            assertFalse(page.isDirty());
        }
    }

    @Test
    void explicitFlushWritesChangesAndLeavesThePageUsable() throws IOException {
        Path path = directory.resolve("data.db");
        try (PageCache cache = PageCache.create(path, 1);
             Page first = cache.getPage(cache.newPage());
             Page second = cache.getPage(first.number())) {
            first.write(0, new byte[] {42});
            assertTrue(second.isDirty());
            assertEquals(0, Files.readAllBytes(path)[0]);
            second.flush();
            assertFalse(first.isDirty());
            assertEquals(42, Files.readAllBytes(path)[0]);
            first.write(0, new byte[] {56});
            assertTrue(first.isDirty());
        }
        assertEquals(56, Files.readAllBytes(path)[0]);
    }
}
