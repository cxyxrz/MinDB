package com.mindb.backend.tm;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * 文件布局为 8 字节大端序最大 XID，随后每个普通事务占 1 字节。
 * 同一实例的操作由对象锁串行化，文件锁防止多个实例同时分配编号。
 */
final class TransactionManagerImpl implements TransactionManager {
    private static final int HEADER_SIZE = Long.BYTES;

    private final FileChannel file;
    private long lastXid;

    private TransactionManagerImpl(FileChannel file) {
        this.file = file;
    }

    static TransactionManager load(Path path, boolean create) throws IOException {
        FileChannel file = create
                ? FileChannel.open(path, CREATE_NEW, READ, WRITE)
                : FileChannel.open(path, READ, WRITE);
        TransactionManagerImpl manager = new TransactionManagerImpl(file);
        try {
            manager.lockFile(path);
            if (create) {
                manager.writeHeader(0);
            } else {
                manager.readHeader();
            }
            return manager;
        } catch (IOException | RuntimeException failure) {
            manager.closeAfterFailure(failure);
            throw failure;
        }
    }

    private void lockFile(Path path) throws IOException {
        try {
            if (file.tryLock() == null) {
                throw new IOException("事务文件已被其他进程占用 " + path);
            }
        } catch (OverlappingFileLockException e) {
            throw new IOException("事务文件已在当前进程打开 " + path, e);
        }
    }

    private void readHeader() throws IOException {
        lastXid = readFully(0, HEADER_SIZE).getLong();
        long records = file.size() - HEADER_SIZE;
        if (lastXid < 0 || lastXid > records) {
            throw new IOException("事务文件头无效或状态记录缺失");
        }
        if (records == lastXid) {
            return;
        }
        // begin 在写入 ACTIVE 后、更新文件头前中断。保留该编号，避免重复分配。
        if (records == lastXid + 1 && readStatus(records) == Status.ACTIVE) {
            writeHeader(records);
            lastXid = records;
            return;
        }
        throw new IOException("事务文件尾部存在异常记录");
    }

    @Override
    public synchronized long begin() throws IOException {
        ensureOpen();
        if (lastXid == Long.MAX_VALUE - HEADER_SIZE) {
            throw new IOException("事务文件已达到最大长度");
        }
        long xid = lastXid + 1;
        // 先保证状态字节落盘，再让文件头指向它。
        writeStatus(xid, Status.ACTIVE);
        writeHeader(xid);
        lastXid = xid;
        return xid;
    }

    @Override
    public synchronized long lastXid() throws IOException {
        ensureOpen();
        return lastXid;
    }

    @Override
    public synchronized Status status(long xid) throws IOException {
        ensureOpen();
        if (xid == SUPER_XID) {
            return Status.COMMITTED;
        }
        requireUserXid(xid);
        return readStatus(xid);
    }

    @Override
    public void commit(long xid) throws IOException {
        finish(xid, Status.COMMITTED);
    }

    @Override
    public void abort(long xid) throws IOException {
        finish(xid, Status.ABORTED);
    }

    private synchronized void finish(long xid, Status target) throws IOException {
        ensureOpen();
        requireUserXid(xid);
        Status current = readStatus(xid);
        if (current == target) {
            return;
        }
        if (current != Status.ACTIVE) {
            throw new IllegalStateException("事务 " + xid + " 已结束，不能从 " + current + " 转为 " + target);
        }
        writeStatus(xid, target);
    }

    private void requireUserXid(long xid) {
        if (xid <= SUPER_XID || xid > lastXid) {
            throw new IllegalArgumentException("无效的普通事务 ID " + xid);
        }
    }

    private static long offset(long xid) {
        return HEADER_SIZE + (xid - 1);
    }

    private Status readStatus(long xid) throws IOException {
        return Status.decode(readFully(offset(xid), 1).get());
    }

    private void writeStatus(long xid, Status status) throws IOException {
        writeAndSync(offset(xid), ByteBuffer.wrap(new byte[] {status.code}));
    }

    private void writeHeader(long xid) throws IOException {
        writeAndSync(0, ByteBuffer.allocate(HEADER_SIZE).putLong(xid).flip());
    }

    private ByteBuffer readFully(long position, int size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining()) {
            int count = file.read(buffer, position + buffer.position());
            if (count < 0) {
                throw new EOFException("事务文件不完整，读取位置 " + position);
            }
        }
        return buffer.flip();
    }

    private void writeAndSync(long position, ByteBuffer buffer) throws IOException {
        try {
            while (buffer.hasRemaining()) {
                file.write(buffer, position + buffer.position());
            }
            file.force(true);
        } catch (IOException failure) {
            // 写入结果未知，禁止使用旧计数器继续分配事务。
            closeAfterFailure(failure);
            throw failure;
        }
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!file.isOpen()) {
            throw new ClosedChannelException();
        }
    }

    private void closeAfterFailure(Exception failure) {
        try {
            close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        file.close();
    }
}
