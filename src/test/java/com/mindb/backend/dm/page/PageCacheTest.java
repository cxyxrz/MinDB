package com.mindb.backend.dm.page;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class PageCacheTest {
    @TempDir
    Path directory;

    @Test
    void appendsAlignedPagesAndContinuesNumberingAfterReopen() throws IOException {
        Path path = directory.resolve("data.db");
        try (PageCache cache = PageCache.create(path, 1)) {
            assertEquals(0, cache.pageCount());
            assertEquals(1, cache.newPage(new byte[] {11}));
            assertEquals(2, cache.newPage(new byte[] {22, 33}));
            try (Page page = cache.getPage(1)) {
                page.write(Page.SIZE - 1, new byte[] {44});
            }
        }
        byte[] data = Files.readAllBytes(path);
        assertEquals(16384, data.length);
        assertEquals(11, data[0]);
        assertEquals(44, data[8191]);
        assertEquals(22, data[8192]);
        try (PageCache cache = PageCache.open(path, 1);
             Page second = cache.getPage(2)) {
            assertEquals(2, cache.pageCount());
            assertArrayEquals(new byte[] {22, 33, 0}, second.read(0, 3));
            assertEquals(3, cache.newPage());
        }
    }

    @Test
    void multipleHandlesShareOneSlotUntilTheLastReturn() throws IOException {
        Path path = directory.resolve("data.db");
        try (PageCache cache = PageCache.create(path, 1)) {
            int one = cache.newPage();
            int two = cache.newPage();
            Page first = cache.getPage(one);
            try (Page second = cache.getPage(one)) {
                first.write(0, new byte[] {99});
                first.close();
                first.close();
                assertThrows(IllegalStateException.class, () -> first.write(0, new byte[] {1}));
                assertThrows(IllegalStateException.class, first::flush);
                assertThrows(IllegalStateException.class, () -> cache.getPage(two));
                assertEquals(99, second.read(0, 1)[0]);
                assertEquals(0, Files.readAllBytes(path)[0]);
            }
            assertEquals(99, Files.readAllBytes(path)[0]);
            try (Page other = cache.getPage(two)) {
                assertEquals(0, other.read(0, 1)[0]);
            }
        }
    }

    @Test
    void closingCacheDefersFileCloseUntilAllPagesReturn() throws IOException {
        Path path = directory.resolve("data.db");
        PageCache cache = PageCache.create(path, 2);
        try (Page first = cache.getPage(cache.newPage());
             Page second = cache.getPage(cache.newPage())) {
            cache.close();
            assertThrows(IllegalStateException.class, () -> cache.getPage(1));
            assertThrows(IllegalStateException.class, cache::newPage);
            assertThrows(IOException.class, () -> PageCache.open(path, 2));
            first.write(1, new byte[] {15});
            second.write(1, new byte[] {25});
        }
        cache.close();
        try (PageCache reopened = PageCache.open(path, 2);
             Page first = reopened.getPage(1);
             Page second = reopened.getPage(2)) {
            assertEquals(15, first.read(1, 1)[0]);
            assertEquals(25, second.read(1, 1)[0]);
        }
    }

    @Test
    void rejectsBadInputAndTruncatedFilesWithoutOverwritingThem() throws IOException {
        Path path = directory.resolve("data.db");
        assertThrows(IllegalArgumentException.class, () -> PageCache.create(path, -1));
        assertThrows(NoSuchFileException.class, () -> PageCache.open(path, 1));
        try (PageCache cache = PageCache.create(path, 1)) {
            assertThrows(FileAlreadyExistsException.class, () -> PageCache.create(path, 1));
            assertThrows(IllegalArgumentException.class, () -> cache.getPage(0));
            assertThrows(IllegalArgumentException.class, () -> cache.getPage(1));
            assertThrows(IllegalArgumentException.class, () -> cache.newPage(new byte[Page.SIZE + 1]));
            assertEquals(0, cache.pageCount());
            assertEquals(0, Files.size(path));
        }
        Files.write(path, new byte[Page.SIZE + 1]);
        assertThrows(IOException.class, () -> PageCache.open(path, 1));
        assertEquals(Page.SIZE + 1, Files.size(path));
    }

    @Test
    void concurrentAllocationAndSharedWritesSurviveRestart() throws Exception {
        Path path = directory.resolve("data.db");
        int count = 24;
        try (PageCache cache = PageCache.create(path, 2);
             Page shared = cache.getPage(cache.newPage());
             var workers = Executors.newFixedThreadPool(6)) {
            var pages = new ArrayList<Future<Integer>>();
            for (int i = 0; i < count; i++) {
                int slot = i;
                pages.add(workers.submit(() -> {
                    int number = cache.newPage(new byte[] {(byte) (slot + 1)});
                    try (Page page = cache.getPage(shared.number())) {
                        page.write(slot, new byte[] {(byte) number});
                    }
                    return number;
                }));
            }
            var numbers = new HashSet<Integer>();
            for (var future : pages) {
                assertTrue(numbers.add(future.get()));
            }
            assertEquals(count + 1, cache.pageCount());
        }
        try (PageCache cache = PageCache.open(path, 2);
             Page shared = cache.getPage(1)) {
            byte[] numbers = shared.read(0, count);
            for (int slot = 0; slot < count; slot++) {
                try (Page page = cache.getPage(numbers[slot])) {
                    assertEquals(slot + 1, page.read(0, 1)[0]);
                }
            }
        }
    }
}
