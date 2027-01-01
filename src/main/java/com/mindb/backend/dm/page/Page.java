package com.mindb.backend.dm.page;

import com.mindb.backend.common.SubArray;
import com.mindb.backend.dm.logger.LogRecord;
import com.mindb.backend.tm.TransactionManager;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Objects;

/**
 * 一次借用的页面引用。多个引用共享页内容，每个引用独立关闭。
 * 读写的偏移量均从页内第 0 个字节开始。
 */
public final class Page implements Closeable {
    public static final int SIZE = 8 * 1024;

    /** 同一页的所有引用都在这个对象上同步，避免写回期间数据被修改。 */
    static final class Frame {
        final int number;
        final byte[] data = new byte[SIZE];
        boolean dirty;

        Frame(int number) {
            this.number = number;
        }
    }

    private final PageCache owner;
    private final Frame frame;
    private boolean closed;

    Page(PageCache owner, Frame frame) {
        this.owner = owner;
        this.frame = frame;
    }

    public int number() {
        return frame.number;
    }

    public boolean isDirty() {
        synchronized (frame) {
            ensureOpen();
            return frame.dirty;
        }
    }

    /** 返回快照，调用方修改结果不会绕过脏页标记。 */
    public byte[] read(int offset, int length) {
        synchronized (frame) {
            ensureOpen();
            Objects.checkFromIndexSize(offset, length, SIZE);
            return Arrays.copyOfRange(frame.data, offset, offset + length);
        }
    }

    public void write(int offset, byte[] data) {
        write(offset, new SubArray(data, 0, data.length));
    }

    /** 兼容原有页操作，未指定事务的写入归入系统事务。 */
    public void write(int offset, SubArray source) {
        try {
            write(TransactionManager.SUPER_XID, offset, source);
        } catch (IOException failure) {
            throw new UncheckedIOException("写入预写日志失败", failure);
        }
    }

    public void write(long xid, int offset, byte[] data) throws IOException {
        write(xid, offset, new SubArray(data, 0, data.length));
    }

    /** 调用方负责事务的开始和结束。持有同一把页锁完成取旧值、写日志和改页。 */
    public void write(long xid, int offset, SubArray source) throws IOException {
        synchronized (frame) {
            ensureOpen();
            Objects.checkFromIndexSize(offset, source.length(), SIZE);
            if (source.length() == 0) {
                return;
            }
            byte[] before = Arrays.copyOfRange(frame.data, offset, offset + source.length());
            byte[] after = Arrays.copyOfRange(source.raw, source.start, source.end);
            owner.log(LogRecord.update(xid, number(), offset, before, after));
            // 日志与内存使用同一份输入快照，调用方修改原数组也不会改变写入内容。
            System.arraycopy(after, 0, frame.data, offset, after.length);
            frame.dirty = true;
        }
    }

    @FunctionalInterface
    public interface LockedOperation<T> {
        T run() throws IOException;
    }

    /**
     * 同一页的多个引用共享这把锁。用于把检查、读取和写入串成一次页内操作。
     * 回调只操作当前页，不借用其他页或关闭引用。每次 write 仍单独记录 WAL。
     */
    public <T> T withLock(LockedOperation<T> operation) throws IOException {
        synchronized (frame) {
            ensureOpen();
            return operation.run();
        }
    }

    /** 提前写回当前页，保留引用。 */
    public void flush() throws IOException {
        synchronized (frame) {
            ensureOpen();
            owner.flush(frame);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("页面引用已关闭，页号 " + number());
        }
    }

    /** 最后一次归还时写回脏页。写回失败则保留引用，允许重试。 */
    @Override
    public void close() throws IOException {
        synchronized (frame) {
            if (!closed) {
                owner.releasePage(number());
                closed = true;
            }
        }
    }
}
