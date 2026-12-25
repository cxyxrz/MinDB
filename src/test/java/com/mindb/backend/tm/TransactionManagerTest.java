package com.mindb.backend.tm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class TransactionManagerTest {
    @TempDir
    Path directory;

    @Test
    void persistsStatesAndContinuesNumberingAfterReopen() throws IOException {
        Path file = directory.resolve("demo.xid");
        try (TransactionManager tm = TransactionManager.create(file)) {
            long first = tm.begin();
            long second = tm.begin();
            long third = tm.begin();
            assertTrue(tm.isActive(first));
            tm.commit(first);
            tm.abort(second);
            assertTrue(tm.isActive(third));
        }

        // 直接检查字节，避免读写实现犯同样的错误而测试仍然通过。
        assertArrayEquals(new byte[] {0, 0, 0, 0, 0, 0, 0, 3, 1, 2, 0}, Files.readAllBytes(file));
        try (TransactionManager tm = TransactionManager.open(file)) {
            assertTrue(tm.isCommitted(1));
            assertTrue(tm.isAborted(2));
            assertTrue(tm.isActive(3));
            assertEquals(4, tm.begin());
        }
    }

    @Test
    void allowsRetriesButProtectsFinalStatesAndReservedIds() throws IOException {
        try (TransactionManager tm = TransactionManager.create(directory.resolve("demo.xid"))) {
            assertTrue(tm.isCommitted(TransactionManager.SUPER_XID));
            assertThrows(IllegalArgumentException.class, () -> tm.abort(0));
            assertThrows(IllegalArgumentException.class, () -> tm.commit(-1));
            assertThrows(IllegalArgumentException.class, () -> tm.status(1));
            assertThrows(IllegalArgumentException.class, () -> tm.commit(Long.MAX_VALUE));

            long first = tm.begin();
            tm.commit(first);
            tm.commit(first);
            assertThrows(IllegalStateException.class, () -> tm.abort(first));
            assertTrue(tm.isCommitted(first));

            long second = tm.begin();
            tm.abort(second);
            tm.abort(second);
            assertThrows(IllegalStateException.class, () -> tm.commit(second));
            assertTrue(tm.isAborted(second));
        }
    }

    @Test
    void protectsExistingFilesAndReleasesLockOnClose() throws IOException {
        Path file = directory.resolve("demo.xid");
        assertThrows(NoSuchFileException.class, () -> TransactionManager.open(file));
        TransactionManager owner = TransactionManager.create(file);
        try (owner) {
            owner.commit(owner.begin());
            assertThrows(FileAlreadyExistsException.class, () -> TransactionManager.create(file));
            assertThrows(IOException.class, () -> TransactionManager.open(file));
        }
        owner.close();
        assertThrows(ClosedChannelException.class, owner::begin);
        assertThrows(ClosedChannelException.class, () -> owner.status(1));
        try (TransactionManager reopened = TransactionManager.open(file)) {
            assertTrue(reopened.isCommitted(1));
        }
    }

    @Test
    void recoversAnInterruptedBeginWithoutReusingItsId() throws IOException {
        Path file = directory.resolve("demo.xid");
        try (TransactionManager tm = TransactionManager.create(file)) {
            tm.commit(tm.begin());
        }
        // 模拟第二个事务的 ACTIVE 字节已落盘，但文件头仍为 1。
        Files.write(file, new byte[] {0}, StandardOpenOption.APPEND);
        try (TransactionManager tm = TransactionManager.open(file)) {
            assertTrue(tm.isCommitted(1));
            assertTrue(tm.isActive(2));
        }
        assertEquals(2, ByteBuffer.wrap(Files.readAllBytes(file)).getLong());
        try (TransactionManager tm = TransactionManager.open(file)) {
            assertEquals(3, tm.begin());
        }
    }

    @Test
    void rejectsTruncationAndUnexpectedTailWithoutOverwritingData() throws IOException {
        Path file = directory.resolve("broken.xid");
        byte[][] malformed = {
                new byte[7],
                ByteBuffer.allocate(8).putLong(-1).array(),
                ByteBuffer.allocate(8).putLong(1).array(),
                ByteBuffer.allocate(9).putLong(0).put((byte) 1).array(),
                new byte[10]
        };
        for (byte[] bytes : malformed) {
            Files.write(file, bytes);
            assertThrows(IOException.class, () -> TransactionManager.open(file));
            assertArrayEquals(bytes, Files.readAllBytes(file));
        }
    }

    @Test
    void rejectsUnknownStatusOnReadAndUpdate() throws IOException {
        Path file = directory.resolve("broken.xid");
        Files.write(file, ByteBuffer.allocate(9).putLong(1).put((byte) 99).array());
        try (TransactionManager tm = TransactionManager.open(file)) {
            assertThrows(IOException.class, () -> tm.status(1));
            assertThrows(IOException.class, () -> tm.commit(1));
        }
    }

    @Test
    void concurrentBeginsAllocateDistinctIds() throws Exception {
        Path file = directory.resolve("concurrent.xid");
        int count = 64;
        try (TransactionManager tm = TransactionManager.create(file);
             var pool = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<Future<Long>>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    long xid = tm.begin();
                    tm.commit(xid);
                    return xid;
                }));
            }
            var ids = new HashSet<Long>();
            for (Future<Long> future : futures) {
                assertTrue(ids.add(future.get()));
            }
        }
        try (TransactionManager tm = TransactionManager.open(file)) {
            for (int xid = 1; xid <= count; xid++) {
                assertTrue(tm.isCommitted(xid));
            }
            assertEquals(count + 1, tm.begin());
        }
    }

    @Test
    void concurrentCommitAndAbortHaveOnlyOneWinner() throws Exception {
        Path file = directory.resolve("race.xid");
        try (TransactionManager tm = TransactionManager.create(file);
             var pool = Executors.newFixedThreadPool(2)) {
            long xid = tm.begin();
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> commit = pool.submit(() -> {
                start.await();
                try {
                    tm.commit(xid);
                    return true;
                } catch (IllegalStateException lostRace) {
                    return false;
                }
            });
            Future<Boolean> abort = pool.submit(() -> {
                start.await();
                try {
                    tm.abort(xid);
                    return true;
                } catch (IllegalStateException lostRace) {
                    return false;
                }
            });
            start.countDown();
            assertNotEquals(commit.get(), abort.get());
            assertEquals(commit.get(), tm.isCommitted(xid));
            assertEquals(abort.get(), tm.isAborted(xid));
        }
    }
}
