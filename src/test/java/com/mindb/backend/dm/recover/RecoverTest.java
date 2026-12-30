package com.mindb.backend.dm.recover;

import com.mindb.backend.dm.logger.LogRecord;
import com.mindb.backend.dm.logger.WriteAheadLog;
import com.mindb.backend.dm.page.Page;
import com.mindb.backend.dm.page.PageCache;
import com.mindb.backend.tm.TransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class RecoverTest {
    @TempDir
    Path directory;

    @Test
    void reverseUndoAndForwardRedoRespectOverlapsOnLegacyPages() throws IOException {
        Path db = directory.resolve("old.db");
        byte[] original = new byte[Page.SIZE];
        Arrays.fill(original, (byte) 7);
        Files.write(db, original);
        try (var cache = PageCache.open(db, 1);
             var tm = TransactionManager.create(directory.resolve("custom.xid"));
             var page = cache.getPage(1)) {
            long active = tm.begin();
            long aborted = tm.begin();
            long committed = tm.begin();
            page.write(active, 1, new byte[] {1, 2, 3, 4});
            page.write(aborted, 2, new byte[] {5, 6, 8});
            page.write(active, 2, new byte[] {9, 10, 11});
            page.write(committed, 3, new byte[] {12});
            page.write(4, new byte[] {13});
            tm.abort(aborted);
            tm.commit(committed);
            tm.begin(); // 此事务没有日志，也要在启动时中止。
        }

        byte[] expected = original.clone();
        expected[3] = 12;
        expected[4] = 13;
        try (var tm = TransactionManager.open(directory.resolve("custom.xid"))) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try (var cache = PageCache.open(db, 1, tm); var page = cache.getPage(1)) {
                    assertArrayEquals(expected, page.read(0, Page.SIZE));
                    assertFalse(page.isDirty());
                }
                assertTrue(tm.isAborted(1));
                assertTrue(tm.isAborted(2));
                assertTrue(tm.isCommitted(3));
                assertTrue(tm.isAborted(4));
            }
            assertEquals(5, tm.begin());
        }
    }

    @Test
    void systemAllocationsRestoreMissingAndPartialPagesBeforeComputingPageCount() throws IOException {
        Path db = directory.resolve("partial.db");
        try (var cache = PageCache.create(db, 1)) {
            cache.newPage(new byte[] {9});
            cache.newPage(new byte[] {2, 3, 4});
            try (var page = cache.getPage(2)) {
                page.write(Page.SIZE - 1, new byte[] {55});
            }
        }
        byte[] expected = Files.readAllBytes(db);
        for (int length : new int[] {Page.SIZE, Page.SIZE + 2, 0}) {
            Files.write(db, Arrays.copyOf(expected, length));
            try (var cache = PageCache.open(db, 1)) {
                assertEquals(2, cache.pageCount());
            }
            assertArrayEquals(expected, Files.readAllBytes(db));
        }
    }

    @Test
    void invalidTransactionIsDetectedBeforeAnyPageOrStatusChange() throws IOException {
        Path db = directory.resolve("test.db");
        Path xid = directory.resolve("test.xid");
        try (var tm = TransactionManager.create(xid); var cache = PageCache.create(db, 1);
             var page = cache.getPage(cache.newPage())) {
            page.write(tm.begin(), 0, new byte[] {11});
            page.write(999L, 1, new byte[] {22});
        }
        byte[] before = Files.readAllBytes(db);
        assertThrows(IOException.class, () -> PageCache.open(db, 1));
        assertArrayEquals(before, Files.readAllBytes(db));
        try (var tm = TransactionManager.open(xid);
             var log = WriteAheadLog.open(directory.resolve("test.db.log"))) {
            assertTrue(tm.isActive(1));
            assertNotNull(log.next());
        }
    }

    @Test
    void transactionFilesCannotSilentlyLoseTheirWal() throws IOException {
        Path db = directory.resolve("test.db");
        Files.write(db, new byte[Page.SIZE]);
        try (var tm = TransactionManager.create(directory.resolve("test.xid"))) {
            tm.begin();
        }
        assertThrows(IOException.class, () -> PageCache.open(db, 1));
        assertFalse(Files.exists(directory.resolve("test.db.log")));
    }

    @Test
    void rejectsMissingLegacyBasePageAndAllocationGap() throws IOException {
        Path db = directory.resolve("gap.db");
        Files.createFile(db);
        try (var log = WriteAheadLog.create(directory.resolve("gap.db.log"))) {
            log.append(LogRecord.allocate(2, new byte[] {42}));
        }
        assertThrows(IOException.class, () -> PageCache.open(db, 1));
        assertEquals(0, Files.size(db));
        Files.write(db, new byte[Page.SIZE]);
        try (var log = WriteAheadLog.open(directory.resolve("gap.db.log"))) {
            log.append(LogRecord.allocate(4, new byte[] {42}));
        }
        assertThrows(IOException.class, () -> PageCache.open(db, 1));
        assertEquals(Page.SIZE, Files.size(db));
    }

    @Test
    void recoveryCanRestartAfterPartialReplayAndTornLogTail() throws IOException {
        Path db = directory.resolve("retry.db");
        Path wal = directory.resolve("retry.db.log");
        Path xid = directory.resolve("retry.xid");
        try (var tm = TransactionManager.create(xid); var cache = PageCache.create(db, 1);
             var page = cache.getPage(cache.newPage(new byte[] {10, 20}))) {
            page.write(tm.begin(), 0, new byte[] {11, 21});
            page.write(tm.begin(), 1, new byte[] {22});
            tm.commit(2);
        }
        long size = Files.size(wal);
        Files.write(wal, new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
        // 模拟恢复时仅还原了第一个字节就再次退出。
        Files.write(db, new byte[] {10}, StandardOpenOption.WRITE);
        try (var cache = PageCache.open(db, 1); var page = cache.getPage(1)) {
            assertArrayEquals(new byte[] {10, 22}, page.read(0, 2));
            assertEquals(size, Files.size(wal));
            page.write(2, new byte[] {33});
        }
        try (var cache = PageCache.open(db, 1); var page = cache.getPage(1)) {
            assertArrayEquals(new byte[] {10, 22, 33}, page.read(0, 3));
        }
    }
}
