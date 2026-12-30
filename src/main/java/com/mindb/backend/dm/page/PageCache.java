package com.mindb.backend.dm.page;

import com.mindb.backend.common.AbstractCache;
import com.mindb.backend.dm.logger.LogRecord;
import com.mindb.backend.dm.logger.WriteAheadLog;
import com.mindb.backend.dm.recover.Recover;
import com.mindb.backend.tm.TransactionManager;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * 固定大小的页文件。页号从 1 开始，容量按同时借用的不同页面数计算。
 * 通用缓存管理每一页的引用，PageCache 负责文件的生命周期。
 */
public final class PageCache implements Closeable {
    private final FileChannel file;
    private final WriteAheadLog wal;
    private final Frames frames;
    private int pageCount;
    private int residentPages;
    private boolean closed;

    private PageCache(FileChannel file, WriteAheadLog wal, int maxPages, int pageCount) {
        this.file = file;
        this.wal = wal;
        this.frames = new Frames(maxPages);
        this.pageCount = pageCount;
    }

    /** 创建空文件。maxPages 为 0 时不限制缓存页数。 */
    public static PageCache create(Path path, int maxPages) throws IOException {
        return load(path, maxPages, true, null);
    }

    /** 启动时自动恢复。对于 bank.db，默认匹配同目录的 bank.xid 和 bank.db.log。 */
    public static PageCache open(Path path, int maxPages) throws IOException {
        return load(path, maxPages, false, null);
    }

    /** 使用调用方已打开的配套 TM 恢复。请在开启新事务前调用，TM 由调用方负责关闭。 */
    public static PageCache open(Path path, int maxPages, TransactionManager tm) throws IOException {
        return load(path, maxPages, false, Objects.requireNonNull(tm));
    }

    private static PageCache load(Path path, int maxPages, boolean create, TransactionManager tm)
            throws IOException {
        if (maxPages < 0) {
            throw new IllegalArgumentException("缓存页数不能为负数");
        }
        Path logPath = path.resolveSibling(path.getFileName() + ".log");
        if (create && Files.exists(logPath)) {
            throw new FileAlreadyExistsException(logPath.toString());
        }
        String name = path.getFileName().toString();
        String base = name.endsWith(".db") ? name.substring(0, name.length() - 3) : name;
        Path xidPath = path.resolveSibling(base + ".xid");
        FileChannel channel = create
                ? FileChannel.open(path, CREATE_NEW, READ, WRITE)
                : FileChannel.open(path, READ, WRITE);
        WriteAheadLog wal = null;
        try {
            try {
                if (channel.tryLock() == null) {
                    throw new IOException("数据文件已被其他进程占用 " + path);
                }
            } catch (OverlappingFileLockException e) {
                throw new IOException("数据文件已在当前进程打开 " + path, e);
            }
            boolean legacy = !create && Files.notExists(logPath);
            if (legacy && (tm != null || !Files.notExists(xidPath))) {
                throw new IOException("事务数据库缺少配套的预写日志 " + logPath);
            }
            long size = channel.size();
            if (size > (long) Integer.MAX_VALUE * Page.SIZE || (legacy && size % Page.SIZE != 0)) {
                throw new IOException("数据文件长度无效 " + size);
            }
            // 只有没有事务文件的旧版裸页文件才允许从当前数据开始新建 WAL。
            wal = create || legacy ? WriteAheadLog.create(logPath) : WriteAheadLog.open(logPath);
            if (!create && !legacy) {
                if (tm != null || Files.notExists(xidPath)) {
                    Recover.run(channel, wal, tm);
                } else {
                    try (TransactionManager detected = TransactionManager.open(xidPath)) {
                        Recover.run(channel, wal, detected);
                    }
                }
            }
            // WAL 可以补全尚未写完的新页，页数必须在恢复完成后计算。
            return new PageCache(channel, wal, maxPages, (int) (channel.size() / Page.SIZE));
        } catch (IOException | RuntimeException failure) {
            if (wal != null) {
                try {
                    wal.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            try {
                channel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    public synchronized int pageCount() {
        ensureOpen();
        return pageCount;
    }

    public int newPage() throws IOException {
        return newPage(new byte[0]);
    }

    /** 追加一整页，初始内容不足一页时尾部补零。刷盘成功后才公布页号。 */
    public synchronized int newPage(byte[] initial) throws IOException {
        ensureOpen();
        if (initial.length > Page.SIZE) {
            throw new IllegalArgumentException("初始数据超过一页");
        }
        if (pageCount == Integer.MAX_VALUE) {
            throw new IOException("页号已耗尽");
        }
        int number = pageCount + 1;
        long start = offset(number);
        if (file.size() != start) {
            throw new IOException("数据文件长度与页数不一致");
        }
        LogRecord allocation = LogRecord.allocate(number, initial);
        ByteBuffer page = ByteBuffer.allocate(Page.SIZE);
        page.put(allocation.after()).rewind();
        log(allocation);
        try {
            writeFully(start, page);
        } catch (IOException failure) {
            try {
                file.truncate(start);
                file.force(true);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        pageCount = number;
        return number;
    }

    /** 每次获取都返回独立引用，请使用 try-with-resources 归还。 */
    public Page getPage(int number) throws IOException {
        if (number < 1 || number > pageCount()) {
            throw new IllegalArgumentException("页号超出范围 " + number);
        }
        return new Page(this, frames.acquire(number));
    }

    void releasePage(int number) throws IOException {
        frames.returnPage(number);
    }

    private static long offset(int number) {
        return (long) (number - 1) * Page.SIZE;
    }

    private Page.Frame readPage(int number) throws IOException {
        Page.Frame frame = new Page.Frame(number);
        ByteBuffer buffer = ByteBuffer.wrap(frame.data);
        long start = offset(number);
        while (buffer.hasRemaining()) {
            if (file.read(buffer, start + buffer.position()) < 0) {
                throw new EOFException("数据页不完整，页号 " + number);
            }
        }
        return frame;
    }

    void log(LogRecord change) throws IOException {
        wal.append(change);
    }

    // 所有修改均已在进入脏页前同步写入 WAL，显式刷盘和最后归还共用此路径。
    void flush(Page.Frame frame) throws IOException {
        synchronized (frame) {
            if (frame.dirty) {
                writeFully(offset(frame.number), ByteBuffer.wrap(frame.data));
                frame.dirty = false;
            }
        }
    }

    private void writeFully(long start, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            file.write(buffer, start + buffer.position());
        }
        file.force(true);
    }

    private void ensureOpen() {
        if (closed || !file.isOpen()) {
            throw new IllegalStateException("页面缓存已关闭");
        }
    }

    // 计入正在读盘的页。即使此时关闭缓存，文件也要保留到最后一页释放。
    private synchronized void retainFile() {
        ensureOpen();
        residentPages++;
    }

    private synchronized void releaseFile() throws IOException {
        if (closed && residentPages == 1) {
            closeFiles();
        }
        residentPages--;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        frames.close();
        if (residentPages == 0) {
            closeFiles();
        }
    }

    private void closeFiles() throws IOException {
        try (file) {
            wal.close();
        }
    }

    private final class Frames extends AbstractCache<Page.Frame> {
        Frames(int maxPages) {
            super(maxPages);
        }

        Page.Frame acquire(int number) throws IOException {
            try {
                return get(number);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("等待页面时被中断，页号 " + number);
            } catch (IOException | RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IOException("获取页面失败，页号 " + number, failure);
            }
        }

        void returnPage(int number) throws IOException {
            release(number);
        }

        @Override
        protected Page.Frame getForCache(long key) throws IOException {
            retainFile();
            try {
                return readPage((int) key);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    releaseFile();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }

        @Override
        protected void releaseForCache(Page.Frame frame) throws IOException {
            flush(frame);
            releaseFile();
        }
    }
}
