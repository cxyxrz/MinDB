package com.mindb.backend.dm.logger;

import com.mindb.backend.dm.page.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class WriteAheadLogTest {
    @TempDir
    Path directory;

    @Test
    void roundTripPreservesSnapshotsAndIndependentReadPosition() throws IOException {
        Path path = directory.resolve("data.db.log");
        byte[] data = {11, 12};
        LogRecord first = LogRecord.allocate(1, data);
        data[0] = 99;
        first.after()[0] = 88;
        try (var log = WriteAheadLog.create(path)) {
            assertThrows(IOException.class, () -> WriteAheadLog.open(path));
            assertNull(log.next());
            assertEquals(8, log.append(first));
            assertArrayEquals(new byte[] {11, 12}, log.next().after());
            assertNull(log.next());
            long pos = Files.size(path);
            assertEquals(pos, log.append(LogRecord.update(9, 1, 17, new byte[] {1, 2}, data)));
            assertEquals(9, log.next().xid());
            log.rewind();
            assertEquals(LogRecord.Type.ALLOCATE, log.next().type());
        }
        try (var log = WriteAheadLog.open(path)) {
            assertEquals(0, log.next().xid());
            LogRecord change = log.next();
            assertEquals(LogRecord.Type.UPDATE, change.type());
            assertEquals(1, change.pageNumber());
            assertEquals(17, change.offset());
            assertArrayEquals(new byte[] {1, 2}, change.before());
            assertArrayEquals(new byte[] {99, 12}, change.after());
            assertNull(log.next());
        }
    }

    @Test
    void incompletePrefixOrBodyIsDiscardedBeforeNextAppend() throws IOException {
        Path path = directory.resolve("tail.log");
        int boundary;
        try (var log = WriteAheadLog.create(path)) {
            log.append(LogRecord.allocate(1, new byte[0]));
            boundary = (int) log.append(LogRecord.update(8, 1, 2, new byte[] {1}, new byte[] {2}));
        }
        byte[] valid = Files.readAllBytes(path);
        for (int cut : new int[] {boundary + 3, boundary + 12, valid.length - 1}) {
            Files.write(path, Arrays.copyOf(valid, cut));
            try (var log = WriteAheadLog.open(path)) {
                assertEquals(boundary, Files.size(path));
                assertEquals(1, log.next().pageNumber());
                assertNull(log.next());
                assertEquals(boundary, log.append(LogRecord.allocate(2, new byte[] {42})));
            }
            try (var log = WriteAheadLog.open(path)) {
                assertEquals(1, log.next().pageNumber());
                assertEquals(2, log.next().pageNumber());
                assertNull(log.next());
            }
        }
    }

    @Test
    void damagedHeaderLengthOrChecksumCannotEraseLaterRecords() throws IOException {
        Path path = directory.resolve("bad.log");
        int second;
        try (var log = WriteAheadLog.create(path)) {
            log.append(LogRecord.allocate(1, new byte[] {13}));
            second = (int) log.append(LogRecord.allocate(2, new byte[] {22}));
        }
        byte[] valid = Files.readAllBytes(path);
        for (int index : new int[] {0, 11, 16, second - 1, valid.length - 1}) {
            byte[] damaged = valid.clone();
            damaged[index] ^= 1;
            Files.write(path, damaged);
            assertThrows(IOException.class, () -> WriteAheadLog.open(path));
            assertArrayEquals(damaged, Files.readAllBytes(path));
        }
    }

    @Test
    void rejectsInvalidUpdatesAndSupportsFullPages() throws IOException {
        byte[] one = {1};
        assertThrows(IllegalArgumentException.class, () -> LogRecord.update(-1, 1, 0, one, one));
        assertThrows(IllegalArgumentException.class, () -> LogRecord.allocate(0, one));
        assertThrows(IllegalArgumentException.class, () -> LogRecord.update(0, 1, Page.SIZE, one, one));
        assertThrows(IllegalArgumentException.class, () -> LogRecord.update(1, 1, 0, one, new byte[2]));
        try (var log = WriteAheadLog.create(directory.resolve("full.log"))) {
            byte[] page = new byte[Page.SIZE];
            page[page.length - 1] = 23;
            log.append(LogRecord.update(1, 1, 0, new byte[Page.SIZE], page));
            assertArrayEquals(page, log.next().after());
        }
    }

    @Test
    void concurrentAppendersGetDistinctOffsetsInReplayOrder() throws Exception {
        Path path = directory.resolve("parallel.log");
        var expected = new TreeMap<Long, Integer>();
        try (var log = WriteAheadLog.create(path); var pool = Executors.newFixedThreadPool(6)) {
            var positions = new ArrayList<Future<Long>>();
            for (int page = 1; page <= 24; page++) {
                LogRecord record = LogRecord.allocate(page, new byte[0]);
                positions.add(pool.submit(() -> log.append(record)));
            }
            for (int i = 0; i < positions.size(); i++) {
                assertNull(expected.put(positions.get(i).get(), i + 1));
            }
        }
        try (var log = WriteAheadLog.open(path)) {
            for (int page : expected.values()) {
                assertEquals(page, log.next().pageNumber());
            }
            assertNull(log.next());
        }
    }
}
