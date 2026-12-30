package com.mindb.backend.dm.pageindex;

import com.mindb.backend.dm.page.Page;
import com.mindb.backend.dm.page.PageCache;
import com.mindb.backend.tm.TransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class PageIndexTest {
    @TempDir
    Path directory;

    private final PageIndex index = new PageIndex();

    @Test
    void picksSmallestFitAndReindexesRemainingBytes() {
        assertTrue(index.reserve(1).isEmpty());
        index.update(1, 1200);
        index.update(2, 300);
        index.update(3, 800);
        try (var slot = index.reserve(500).orElseThrow()) {
            assertEquals(3, slot.pageNumber());
            assertEquals(800, slot.freeSpace());
            slot.finish(300);
        }
        try (var large = index.reserve(500).orElseThrow();
             var first = index.reserve(300).orElseThrow();
             var second = index.reserve(300).orElseThrow()) {
            assertEquals(1, large.pageNumber());
            assertEquals(2, first.pageNumber());
            assertEquals(3, second.pageNumber());
            assertTrue(index.reserve(1).isEmpty());
        }
    }

    @Test
    void updatingOnePageNeverLeavesStaleEntries() {
        index.update(1, 100);
        index.update(1, 100);
        index.update(1, 20);
        assertTrue(index.reserve(21).isEmpty());
        index.update(1, Page.SIZE);
        try (var slot = index.reserve(Page.SIZE).orElseThrow()) {
            assertTrue(index.reserve(1).isEmpty());
            slot.finish(0);
        }
        assertTrue(index.reserve(1).isEmpty());
        index.update(1, 1);
        index.update(1, 0);
        assertTrue(index.reserve(1).isEmpty());
    }

    @Test
    void abandonedReservationReturnsToQueueWithoutOverwritingAnotherOwner() {
        index.update(1, 64);
        index.update(2, 64);
        assertThrows(IOException.class, () -> {
            try (var slot = index.reserve(64).orElseThrow()) {
                assertEquals(1, slot.pageNumber());
                throw new IOException("模拟写入前获取页面失败");
            }
        });
        try (var next = index.reserve(64).orElseThrow();
             var old = index.reserve(64).orElseThrow()) {
            assertEquals(2, next.pageNumber());
            assertEquals(1, old.pageNumber());
            assertThrows(IllegalStateException.class, () -> index.update(1, 100));
            old.finish(12);
            try (var current = index.reserve(12).orElseThrow()) {
                assertEquals(1, current.pageNumber());
                old.close();
                assertThrows(IllegalStateException.class, () -> old.finish(64));
                assertTrue(index.reserve(1).isEmpty());
            }
        }
    }

    @Test
    void rejectsInvalidValuesWithoutLosingSpace() {
        index.update(1, 1);
        assertThrows(IllegalArgumentException.class, () -> index.update(0, 1));
        assertThrows(IllegalArgumentException.class, () -> index.update(1, -1));
        assertThrows(IllegalArgumentException.class, () -> index.update(1, Page.SIZE + 1));
        assertThrows(IllegalArgumentException.class, () -> index.reserve(0));
        assertThrows(IllegalArgumentException.class, () -> index.reserve(Page.SIZE + 1));
        try (var slot = index.reserve(1).orElseThrow()) {
            assertThrows(IllegalArgumentException.class, () -> slot.finish(-1));
            assertTrue(index.reserve(1).isEmpty());
            slot.finish(0);
        }
    }

    @Test
    void concurrentReservationsHoldEachPageAtMostOnce() throws Exception {
        for (int number = 1; number <= 8; number++) {
            index.update(number, 100);
        }
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<Optional<PageIndex.Reservation>>>();
        try (var pool = Executors.newFixedThreadPool(16)) {
            for (int i = 0; i < 64; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return index.reserve(100);
                }));
            }
            start.countDown();
            var held = new ArrayList<PageIndex.Reservation>();
            for (var result : results) {
                result.get().ifPresent(held::add);
            }
            assertEquals(8, held.size());
            var numbers = new HashSet<Integer>();
            for (var slot : held) {
                assertTrue(numbers.add(slot.pageNumber()));
                slot.finish(0);
            }
            assertTrue(index.reserve(1).isEmpty());
        }
    }

    // 仅用于测试的页格式，前四个字节记录下一个可写偏移量。
    private static byte[] header(int freeSpace) {
        return ByteBuffer.allocate(4).putInt(Page.SIZE - freeSpace).array();
    }

    private static int readSpace(Page page) {
        return Page.SIZE - ByteBuffer.wrap(page.read(0, 4)).getInt();
    }

    @Test
    void rebuildUsesRecoveredHeadersWithOnlyOneCacheSlot() throws IOException {
        Path db = directory.resolve("index.db");
        try (var tm = TransactionManager.create(directory.resolve("index.xid"));
             var cache = PageCache.create(db, 1)) {
            cache.newPage(header(0));
            cache.newPage(header(800));
            cache.newPage(header(1200));
            try (var page = cache.getPage(2)) {
                page.write(tm.begin(), 0, header(300));
            }
        }
        try (var cache = PageCache.open(db, 1)) {
            var rebuilt = PageIndex.rebuild(cache, PageIndexTest::readSpace);
            try (var slot = rebuilt.reserve(500).orElseThrow();
                 var page = cache.getPage(slot.pageNumber())) {
                assertEquals(2, slot.pageNumber());
                assertEquals(800, slot.freeSpace());
                page.write(Page.SIZE - 800, new byte[500]);
                page.write(0, header(300));
                slot.finish(readSpace(page));
            }
        }
        try (var cache = PageCache.open(db, 1)) {
            var rebuilt = PageIndex.rebuild(cache, PageIndexTest::readSpace);
            try (var large = rebuilt.reserve(500).orElseThrow();
                 var small = rebuilt.reserve(300).orElseThrow()) {
                assertEquals(3, large.pageNumber());
                assertEquals(2, small.pageNumber());
                assertEquals(300, small.freeSpace());
                assertTrue(rebuilt.reserve(1).isEmpty());
            }
        }
    }

    @Test
    void failedRebuildReleasesBorrowedPage() throws IOException {
        try (var cache = PageCache.create(directory.resolve("pages.db"), 1)) {
            cache.newPage();
            cache.newPage();
            assertThrows(IOException.class, () -> PageIndex.rebuild(cache, page -> {
                throw new IOException("无法解析页头");
            }));
            try (var page = cache.getPage(2)) {
                assertEquals(2, page.number());
            }
        }
    }
}
