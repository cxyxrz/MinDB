package com.mindb.backend.dm.dataitem;

import com.mindb.backend.dm.logger.WriteAheadLog;
import com.mindb.backend.dm.page.Page;
import com.mindb.backend.dm.page.PageCache;
import com.mindb.backend.dm.pageindex.PageIndex;
import com.mindb.backend.tm.TransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.mindb.backend.tm.TransactionManager.SUPER_XID;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class DataItemTest {
    @TempDir
    Path directory;

    @Test
    void uidAndLayoutSurviveReopenAndSnapshotsAreIndependent() throws IOException {
        Path path = directory.resolve("items.db");
        long uid;
        DataItem item;
        try (var cache = PageCache.create(path, 1);
             var page = cache.getPage(DataPage.create(cache))) {
            byte[] input = {10, 20};
            item = DataItem.insert(page, SUPER_XID, input);
            uid = item.uid();
            assertEquals((1L << 32) | 8, uid);
            assertArrayEquals(new byte[] {0, 13, 1, 0, 2, 10, 20}, page.read(6, 7));
            input[0] = 99;
            item.read()[1] = 99;
            assertArrayEquals(new byte[] {10, 20}, item.read());
            assertEquals(Page.SIZE - 13, DataPage.freeSpace(page));
        }
        assertThrows(IllegalStateException.class, item::read);
        try (var cache = PageCache.open(path, 1);
             var page = cache.getPage(DataItem.pageNumber(uid))) {
            assertArrayEquals(new byte[] {10, 20}, DataItem.open(page, uid).orElseThrow().read());
        }
    }

    @Test
    void emptyPayloadExactFitAndOverflow() throws IOException {
        try (var cache = PageCache.create(directory.resolve("capacity.db"), 1);
             var page = cache.getPage(DataPage.create(cache))) {
            assertEquals(8181, DataItem.MAX_PAYLOAD);
            assertThrows(IllegalArgumentException.class,
                    () -> DataItem.insert(page, SUPER_XID, new byte[DataItem.MAX_PAYLOAD + 1]));
            assertThrows(IllegalArgumentException.class, () -> DataItem.insert(page, -1, new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> DataItem.storageSize(-1));
            assertFalse(page.isDirty());
            byte[] payload = new byte[DataItem.MAX_PAYLOAD];
            payload[payload.length - 1] = 7;
            DataItem item = DataItem.insert(page, SUPER_XID, payload);
            assertEquals(0, DataPage.freeSpace(page));
            assertThrows(IllegalStateException.class, () -> DataItem.insert(page, SUPER_XID, new byte[0]));
            assertArrayEquals(payload, item.read());
        }
        try (var cache = PageCache.open(directory.resolve("capacity.db"), 1);
             var page = cache.getPage(DataPage.create(cache))) {
            var empty = DataItem.insert(page, SUPER_XID, new byte[0]);
            assertEquals(0, empty.read().length);
            assertEquals(Page.SIZE - DataPage.HEADER_SIZE - DataItem.HEADER_SIZE, DataPage.freeSpace(page));
        }
    }

    @Test
    void updateAndInvalidationAreVisibleThroughAllHandlesWithoutMovingNeighbors() throws IOException {
        Path path = directory.resolve("updates.db");
        long firstUid;
        long nextUid;
        try (var cache = PageCache.create(path, 1);
             var page = cache.getPage(DataPage.create(cache));
             var other = cache.getPage(page.number())) {
            var first = DataItem.insert(page, SUPER_XID, new byte[] {1, 2});
            firstUid = first.uid();
            nextUid = DataItem.insert(page, SUPER_XID, new byte[] {3}).uid();
            var shared = DataItem.open(other, firstUid).orElseThrow();
            int free = DataPage.freeSpace(page);
            assertThrows(IllegalArgumentException.class, () -> shared.update(SUPER_XID, new byte[3]));
            first.update(SUPER_XID, new byte[] {4, 5});
            assertArrayEquals(new byte[] {4, 5}, shared.read());
            assertTrue(shared.invalidate(SUPER_XID));
            assertFalse(first.isValid());
            assertFalse(first.invalidate(SUPER_XID));
            assertThrows(IllegalStateException.class, first::read);
            assertThrows(IllegalStateException.class, () -> first.update(SUPER_XID, new byte[2]));
            assertEquals(free, DataPage.freeSpace(page));
        }
        try (var cache = PageCache.open(path, 1); var page = cache.getPage(1)) {
            assertTrue(DataItem.open(page, firstUid).isEmpty());
            assertArrayEquals(new byte[] {3}, DataItem.open(page, nextUid).orElseThrow().read());
        }
    }

    @Test
    void rejectsWrongPageAndOffsetsInsideUserData() throws IOException {
        try (var cache = PageCache.create(directory.resolve("uid.db"), 2);
             var page = cache.getPage(DataPage.create(cache));
             var other = cache.getPage(DataPage.create(cache))) {
            // 内容刻意伪装成一条长度为 0 的有效记录。
            long uid = DataItem.insert(page, SUPER_XID, new byte[] {1, 0, 0}).uid();
            assertThrows(IllegalArgumentException.class, () -> DataItem.open(other, uid));
            assertThrows(IllegalArgumentException.class, () -> DataItem.open(page, uid + 3));
            assertThrows(IllegalArgumentException.class, () -> DataItem.open(page, uid - 1));
            assertThrows(IllegalArgumentException.class, () -> DataItem.pageNumber(8));
            assertThrows(IllegalArgumentException.class, () -> DataItem.pageNumber((1L << 32) | Page.SIZE));
            assertTrue(DataItem.open(page, uid + 6).isEmpty());
        }
    }

    @Test
    void malformedHeadersFailWithoutReadingOutsidePage() throws IOException {
        try (var cache = PageCache.create(directory.resolve("bad.db"), 1);
             var page = cache.getPage(DataPage.create(cache))) {
            var item = DataItem.insert(page, SUPER_XID, new byte[] {9});
            page.write(8, new byte[] {2});
            assertThrows(IOException.class, () -> DataItem.open(page, item.uid()));
            assertThrows(IOException.class, item::read);
            page.write(8, new byte[] {1, -1, -1});
            assertThrows(IOException.class, () -> DataItem.open(page, item.uid()));
            page.write(6, new byte[] {0, 9});
            assertThrows(IOException.class, () -> DataItem.open(page, item.uid()));
            page.write(6, new byte[] {-1, -1});
            assertThrows(IOException.class, () -> DataPage.freeSpace(page));
            assertThrows(IOException.class, () -> DataItem.insert(page, SUPER_XID, new byte[0]));
        }
    }

    @Test
    void pageIndexSkipsRawPagesAndTracksActualUsage() throws IOException {
        Path path = directory.resolve("index.db");
        try (var cache = PageCache.create(path, 1)) {
            try (var raw = cache.getPage(cache.newPage(new byte[] {42}))) {
                assertEquals(0, DataPage.freeSpace(raw));
                assertThrows(IOException.class, () -> DataItem.insert(raw, SUPER_XID, new byte[0]));
                assertFalse(raw.isDirty());
            }
            int number = DataPage.create(cache);
            var index = PageIndex.rebuild(cache, DataPage::freeSpace);
            int size = DataItem.storageSize(10);
            try (var slot = index.reserve(size).orElseThrow();
                 var page = cache.getPage(slot.pageNumber())) {
                assertEquals(number, slot.pageNumber());
                assertTrue(index.reserve(1).isEmpty());
                try {
                    DataItem.insert(page, SUPER_XID, new byte[10]);
                } finally {
                    slot.finish(DataPage.freeSpace(page));
                }
            }
            assertTrue(index.reserve(Page.SIZE - DataPage.HEADER_SIZE).isEmpty());
        }
        try (var cache = PageCache.open(path, 1)) {
            var index = PageIndex.rebuild(cache, DataPage::freeSpace);
            try (var slot = index.reserve(1).orElseThrow()) {
                assertEquals(2, slot.pageNumber());
                assertEquals(Page.SIZE - 8 - 13, slot.freeSpace());
                assertTrue(index.reserve(1).isEmpty());
            }
        }
    }

    @Test
    void recoverySkipsUncommittedInsertAndPreservesLaterCommittedUid() throws IOException {
        Path path = directory.resolve("records.db");
        long lost;
        long kept;
        int free;
        try (var tm = TransactionManager.create(directory.resolve("records.xid"));
             var cache = PageCache.create(path, 1);
             var page = cache.getPage(DataPage.create(cache))) {
            lost = DataItem.insert(page, tm.begin(), new byte[] {1, 2, 3}).uid();
            long xid = tm.begin();
            var item = DataItem.insert(page, xid, new byte[] {4});
            kept = item.uid();
            item.update(xid, new byte[] {5});
            tm.commit(xid);
            long aborted = tm.begin();
            item.update(aborted, new byte[] {6});
            tm.abort(aborted);
            item.invalidate(tm.begin());
            free = DataPage.freeSpace(page);
            page.flush();
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try (var cache = PageCache.open(path, 1); var page = cache.getPage(1)) {
                assertTrue(DataItem.open(page, lost).isEmpty());
                assertArrayEquals(new byte[] {5}, DataItem.open(page, kept).orElseThrow().read());
                assertEquals(free, DataPage.freeSpace(page));
                if (attempt == 1) {
                    long next = DataItem.insert(page, SUPER_XID, new byte[] {7}).uid();
                    assertEquals(kept + DataItem.storageSize(1), next);
                }
            }
        }
    }

    @Test
    void crashBetweenReservationAndPublicationLeavesNoReadablePartialRecord() throws IOException {
        Path db = directory.resolve("original.db");
        long uid;
        try (var cache = PageCache.create(db, 1);
             var page = cache.getPage(DataPage.create(cache))) {
            uid = DataItem.insert(page, SUPER_XID, new byte[] {1, 2}).uid();
        }
        var log = directory.resolve("original.db.log");
        byte[] bytes = Files.readAllBytes(log);
        try (var wal = WriteAheadLog.open(log)) {
            assertNotNull(wal.next()); // 创建记录页
            for (int step = 1; step <= 2; step++) {
                assertNotNull(wal.next()); // 仅写入无效头，或已经推进页头
                String name = "cut-" + step + ".db";
                Path copy = Files.createFile(directory.resolve(name));
                Files.write(directory.resolve(name + ".log"), Arrays.copyOf(bytes, (int) wal.position()));
                // 数据尚未写回，只依靠截断位置之前的完整 WAL 恢复。
                try (var cache = PageCache.open(copy, 1); var page = cache.getPage(1)) {
                    assertTrue(DataItem.open(page, uid).isEmpty());
                    var next = DataItem.insert(page, SUPER_XID, new byte[] {9});
                    assertEquals(step == 1 ? uid : uid + DataItem.storageSize(2), next.uid());
                    assertArrayEquals(new byte[] {9}, DataItem.open(page, next.uid()).orElseThrow().read());
                }
            }
        }
    }

    @Test
    void concurrentAppendsAcrossPageHandlesDoNotOverlap() throws Exception {
        try (var cache = PageCache.create(directory.resolve("concurrent.db"), 1);
             var page = cache.getPage(DataPage.create(cache));
             var pool = Executors.newFixedThreadPool(6)) {
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<Long>>();
            for (int i = 0; i < 24; i++) {
                byte value = (byte) i;
                results.add(pool.submit(() -> {
                    try (var handle = cache.getPage(page.number())) {
                        start.await();
                        return DataItem.insert(handle, SUPER_XID, new byte[] {value}).uid();
                    }
                }));
            }
            start.countDown();
            var seen = new HashSet<Long>();
            for (int i = 0; i < results.size(); i++) {
                long uid = results.get(i).get();
                assertTrue(seen.add(uid));
                assertArrayEquals(new byte[] {(byte) i}, DataItem.open(page, uid).orElseThrow().read());
            }
            assertEquals(Page.SIZE - 8 - results.size() * 4, DataPage.freeSpace(page));
        }
    }
}
