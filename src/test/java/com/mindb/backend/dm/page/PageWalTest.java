package com.mindb.backend.dm.page;

import com.mindb.backend.dm.logger.LogRecord;
import com.mindb.backend.dm.logger.WriteAheadLog;
import com.mindb.backend.tm.TransactionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PageWalTest {
    @TempDir
    Path directory;

    private static byte[] amount(int value) {
        return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
    }

    // 独立 JVM 只刷第一页，然后按参数决定是否提交。退出时不走页面归还路径。
    public static class Transfer {
        public static void main(String[] args) throws IOException {
            Path dir = Path.of(args[0]);
            var tm = TransactionManager.create(dir.resolve("bank.xid"));
            var cache = PageCache.create(dir.resolve("bank.db"), 2);
            Page from = cache.getPage(cache.newPage(amount(1000)));
            Page to = cache.getPage(cache.newPage(amount(1000)));
            long xid = tm.begin();
            from.write(xid, 0, amount(900));
            to.write(xid, 0, amount(1100));
            from.flush();
            if (Boolean.parseBoolean(args[1])) {
                tm.commit(xid);
            }
        }
    }

    private void runTransfer(boolean commit) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                Transfer.class.getName(), directory.toString(), Boolean.toString(commit))
                .inheritIO().start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }

        assertDiskBalances(900, 1000);
    }

    private void assertDiskBalances(int first, int second) throws IOException {
        ByteBuffer disk = ByteBuffer.wrap(Files.readAllBytes(directory.resolve("bank.db")));
        assertEquals(first, disk.getInt(0));
        assertEquals(second, disk.getInt(Page.SIZE));
    }

    @Test
    void committedChangesSurviveProcessExitInWalEvenWhenOnlyOnePageWasFlushed() throws Exception {
        runTransfer(true);
        try (var tm = TransactionManager.open(directory.resolve("bank.xid"));
             var log = WriteAheadLog.open(directory.resolve("bank.db.log"))) {
            assertEquals(LogRecord.Type.ALLOCATE, log.next().type());
            assertEquals(LogRecord.Type.ALLOCATE, log.next().type());
            LogRecord debit = log.next();
            LogRecord credit = log.next();
            assertTrue(tm.isCommitted(debit.xid()));
            assertEquals(1, debit.xid());
            assertEquals(debit.xid(), credit.xid());
            assertEquals(1, debit.pageNumber());
            assertEquals(2, credit.pageNumber());
            assertArrayEquals(amount(1000), debit.before());
            assertArrayEquals(amount(900), debit.after());
            assertArrayEquals(amount(1000), credit.before());
            assertArrayEquals(amount(1100), credit.after());
            assertNull(log.next());
        }

        try (var cache = PageCache.open(directory.resolve("bank.db"), 1);
             var page = cache.getPage(2)) {
            assertArrayEquals(amount(1100), page.read(0, 4));
        }
        assertDiskBalances(900, 1100);
    }

    @Test
    void uncommittedTransferIsUndoneOnOpenAndStaysUndone() throws Exception {
        runTransfer(false);
        Path log = directory.resolve("bank.db.log");
        byte[] before = Files.readAllBytes(log);
        for (int i = 0; i < 2; i++) {
            try (var cache = PageCache.open(directory.resolve("bank.db"), 1);
                 var page = cache.getPage(1)) {
                assertArrayEquals(amount(1000), page.read(0, 4));
            }
            assertDiskBalances(1000, 1000);
            assertArrayEquals(before, Files.readAllBytes(log));
            try (var tm = TransactionManager.open(directory.resolve("bank.xid"))) {
                assertTrue(tm.isAborted(1));
            }
        }
    }

    @Test
    void failedLogAppendCannotDirtyModifyOrAllocateAPage() throws IOException {
        Path db = directory.resolve("data.db");
        try (var cache = PageCache.create(db, 1);
             var page = cache.getPage(cache.newPage(new byte[] {33}))) {
            // 模拟底层日志文件异常变化，使下一次 append 失败。
            Files.write(directory.resolve("data.db.log"), new byte[] {0}, StandardOpenOption.APPEND);
            assertThrows(IOException.class, () -> page.write(1L, 0, new byte[] {44}));
            assertThrows(UncheckedIOException.class, () -> page.write(0, new byte[] {55}));
            assertFalse(page.isDirty());
            assertEquals(33, page.read(0, 1)[0]);
            assertThrows(IOException.class, cache::newPage);
            assertEquals(1, cache.pageCount());
        }
        assertEquals(Page.SIZE, Files.size(db));
        assertEquals(33, Files.readAllBytes(db)[0]);
    }

    @Test
    void legacyPageChangesUseCurrentMemoryImageAndFlushDoesNotDuplicateLog() throws IOException {
        Path db = directory.resolve("old.db");
        byte[] original = new byte[Page.SIZE];
        original[7] = 3;
        Files.write(db, original);
        try (var cache = PageCache.open(db, 1); var page = cache.getPage(1)) {
            page.write(7, new byte[] {4});
            page.write(12L, 7, new byte[] {5});
            page.write(0, new byte[0]);
            assertThrows(IndexOutOfBoundsException.class, () -> page.write(Page.SIZE, new byte[] {1}));
            assertEquals(3, Files.readAllBytes(db)[7]);
            page.flush();
            page.flush();
        }
        try (var log = WriteAheadLog.open(directory.resolve("old.db.log"))) {
            LogRecord first = log.next();
            assertEquals(TransactionManager.SUPER_XID, first.xid());
            assertArrayEquals(new byte[] {3}, first.before());
            LogRecord second = log.next();
            assertEquals(12, second.xid());
            assertEquals(7, second.offset());
            assertArrayEquals(new byte[] {4}, second.before());
            assertArrayEquals(new byte[] {5}, second.after());
            assertNull(log.next());
        }
    }
}
