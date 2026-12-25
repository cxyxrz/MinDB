package com.mindb.backend.common;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 按引用计数管理共享资源。每次成功 get 都应在 finally 中配对调用一次 release。
 * 锁只保护缓存状态，资源内容的并发读写由使用者协调。
 */
public abstract class AbstractCache<T> implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Long, Entry> entries = new HashMap<>();
    private final int maxResources;
    private boolean closed;

    private final class Entry {
        final Condition changed = lock.newCondition();
        T value;
        // 加载或释放期间保留条目，引用数为 0，同一个键的请求必须等待。
        int references;
    }

    /** 容量按不同的键计数，正在加载和释放的资源也占用名额。0 表示不限容量。 */
    protected AbstractCache(int maxResources) {
        if (maxResources < 0) {
            throw new IllegalArgumentException("缓存容量不能为负数");
        }
        this.maxResources = maxResources;
    }

    /** 从外部加载资源。不同键的加载可以并行，返回值必须非空。 */
    protected abstract T getForCache(long key) throws Exception;

    /** 写回或释放资源。失败时应保留资源，以便调用方重试最后一次 release。 */
    protected abstract void releaseForCache(T value) throws IOException;

    protected final T get(long key) throws Exception {
        Entry entry;
        lock.lockInterruptibly();
        try {
            while (true) {
                if (closed) {
                    throw new IllegalStateException("缓存已关闭");
                }
                entry = entries.get(key);
                if (entry == null) {
                    if (maxResources > 0 && entries.size() >= maxResources) {
                        throw new IllegalStateException("缓存容量已满");
                    }
                    entry = new Entry();
                    entries.put(key, entry);
                    break;
                }
                if (entry.references > 0) {
                    entry.references++;
                    return entry.value;
                }
                entry.changed.await();
            }
        } finally {
            lock.unlock();
        }

        // 已为该键预留名额。磁盘 I/O 在锁外执行，避免阻塞其他键。
        T value;
        try {
            value = Objects.requireNonNull(getForCache(key), "加载结果不能为空");
        } catch (Exception | Error failure) {
            removeEntry(key, entry);
            throw failure;
        }

        lock.lock();
        try {
            if (!closed) {
                entry.value = value;
                entry.references = 1;
                entry.changed.signalAll();
                return value;
            }
        } finally {
            lock.unlock();
        }

        // 加载过程中缓存已关闭，资源还没有交给调用方。
        try {
            releaseForCache(value);
        } finally {
            removeEntry(key, entry);
        }
        throw new IllegalStateException("加载过程中缓存已关闭");
    }

    protected final void release(long key) throws IOException {
        Entry entry;
        lock.lock();
        try {
            entry = entries.get(key);
            if (entry == null || entry.references == 0) {
                throw new IllegalStateException("没有可归还的引用，键为 " + key);
            }
            entry.references--;
            if (entry.references > 0) {
                return;
            }
        } finally {
            lock.unlock();
        }

        // 写回结束前保持占位，避免另一个线程从磁盘读到旧数据。
        try {
            releaseForCache(entry.value);
        } catch (IOException | RuntimeException | Error failure) {
            lock.lock();
            try {
                entry.references = 1;
                entry.changed.signalAll();
            } finally {
                lock.unlock();
            }
            throw failure;
        }
        removeEntry(key, entry);
    }

    private void removeEntry(long key, Entry entry) {
        lock.lock();
        try {
            entries.remove(key);
            entry.changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** 停止接收请求并唤醒等待者。已借出的资源由最后一次 release 负责释放。 */
    @Override
    public final void close() {
        lock.lock();
        try {
            closed = true;
            for (Entry entry : entries.values()) {
                entry.changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }
}
