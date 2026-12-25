package com.mindb.backend.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class AbstractCacheTest {
    private static class PageCache extends AbstractCache<byte[]> {
        final AtomicInteger loads = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();

        PageCache(int capacity) {
            super(capacity);
        }

        @Override
        protected byte[] getForCache(long key) throws Exception {
            loads.incrementAndGet();
            return new byte[32];
        }

        @Override
        protected void releaseForCache(byte[] page) throws IOException {
            releases.incrementAndGet();
        }
    }

    // 用闩锁控制加载结束的时机，独立验证命中、容量限制和关闭行为。
    private static class SlowCache extends PageCache {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        SlowCache() {
            super(2);
        }

        @Override
        protected byte[] getForCache(long key) throws Exception {
            if (key == 1) {
                started.countDown();
                assertTrue(resume.await(5, SECONDS));
            }
            return super.getForCache(key);
        }
    }

    @Test
    void lastReleaseEvictsAndFreesCapacity() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new PageCache(-1));
        try (var cache = new PageCache(1)) {
            byte[] page = cache.get(1);
            assertSame(page, cache.get(1));
            cache.release(1);
            assertEquals(0, cache.releases.get());
            assertThrows(IllegalStateException.class, () -> cache.get(2));
            cache.release(1);
            assertEquals(1, cache.releases.get());
            assertThrows(IllegalStateException.class, () -> cache.release(1));
            assertNotSame(page, cache.get(1));
            cache.release(1);
            cache.get(2);
            cache.release(2);
        }
    }

    @Test
    void concurrentCallersShareOneLoadWhileOtherKeysProgress() throws Exception {
        try (var cache = new SlowCache(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<byte[]> first = pool.submit(() -> cache.get(1));
            var readers = new ArrayList<Future<byte[]>>();
            try {
                assertTrue(cache.started.await(2, SECONDS));
                for (int i = 0; i < 16; i++) {
                    readers.add(pool.submit(() -> cache.get(1)));
                }
                Future<byte[]> other = pool.submit(() -> cache.get(2));
                assertNotNull(other.get(2, SECONDS));
                assertThrows(IllegalStateException.class, () -> cache.get(3));
            } finally {
                cache.resume.countDown();
            }
            byte[] page = first.get(2, SECONDS);
            for (Future<byte[]> reader : readers) {
                assertSame(page, reader.get(2, SECONDS));
                cache.release(1);
            }
            assertEquals(2, cache.loads.get());
            assertEquals(0, cache.releases.get());
            cache.release(1);
            cache.release(2);
            assertEquals(2, cache.releases.get());
        }
    }

    @Test
    void failedLoadWakesAnotherCallerAndReturnsCapacity() throws Exception {
        var attempts = new AtomicInteger();
        try (var cache = new SlowCache() {
            @Override
            protected byte[] getForCache(long key) throws Exception {
                if (attempts.incrementAndGet() == 1) {
                    started.countDown();
                    assertTrue(resume.await(5, SECONDS));
                    throw new IOException("模拟读盘失败");
                }
                return super.getForCache(key);
            }
        }; var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<byte[]> first = pool.submit(() -> cache.get(1));
            assertTrue(cache.started.await(2, SECONDS));
            Future<byte[]> retry = pool.submit(() -> cache.get(1));
            cache.resume.countDown();
            var failure = assertThrows(ExecutionException.class, () -> first.get(2, SECONDS));
            assertInstanceOf(IOException.class, failure.getCause());
            assertNotNull(retry.get(2, SECONDS));
            cache.get(2);
            cache.release(1);
            cache.release(2);
        }
    }

    @Test
    void failedWriteBackPreservesThePageForRetry() throws Exception {
        try (var cache = new PageCache(1) {
            @Override
            protected void releaseForCache(byte[] page) throws IOException {
                if (releases.incrementAndGet() == 1) {
                    throw new IOException("模拟写回失败");
                }
                if (releases.get() == 2) {
                    assertEquals(42, page[0]);
                }
            }
        }) {
            byte[] page = cache.get(1);
            page[0] = 42;
            assertThrows(IOException.class, () -> cache.release(1));
            assertThrows(IllegalStateException.class, () -> cache.get(2));
            cache.release(1);
            assertEquals(2, cache.releases.get());
            byte[] replacement = cache.get(1);
            assertNotSame(page, replacement);
            cache.release(1);
        }
    }

    @Test
    void closeRejectsGetsAndKeepsBorrowedPagesAliveUntilReturned() throws Exception {
        var cache = new PageCache(0);
        cache.get(1);
        cache.get(1);
        cache.get(2);
        cache.close();
        cache.close();
        assertThrows(IllegalStateException.class, () -> cache.get(1));
        assertThrows(IllegalStateException.class, () -> cache.get(3));
        cache.release(1);
        assertEquals(0, cache.releases.get());
        cache.release(1);
        cache.release(2);
        assertEquals(2, cache.releases.get());
    }

    @Test
    void closeWakesWaitersAndDisposesOfUnpublishedPage() throws Exception {
        var cache = new SlowCache();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<byte[]> first = pool.submit(() -> cache.get(1));
            try {
                assertTrue(cache.started.await(2, SECONDS));
                Future<byte[]> waiter = pool.submit(() -> cache.get(1));
                cache.close();
                var failure = assertThrows(ExecutionException.class, () -> waiter.get(2, SECONDS));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertEquals(0, cache.releases.get());
            } finally {
                cache.resume.countDown();
            }
            var failure = assertThrows(ExecutionException.class, () -> first.get(2, SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(1, cache.releases.get());
        }
    }
}
