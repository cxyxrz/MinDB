package com.mindb.backend.dm.logger;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.util.zip.CRC32C;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * 顺序追加的预写日志。文件以 MINWAL01 开头，每条记录由长度、长度反码、
 * CRC32C 和正文组成。读游标与追加位置互相独立。
 */
public final class WriteAheadLog implements Closeable {
    private static final long MAGIC = 0x4d494e57414c3031L;
    private static final int HEADER_BYTES = Long.BYTES;
    private static final int PREFIX_BYTES = 3 * Integer.BYTES;

    private final FileChannel file;
    private long end = HEADER_BYTES;
    private long cursor = HEADER_BYTES;

    private WriteAheadLog(FileChannel file) {
        this.file = file;
    }

    public static WriteAheadLog create(Path path) throws IOException {
        return load(path, true);
    }

    public static WriteAheadLog open(Path path) throws IOException {
        return load(path, false);
    }

    private static WriteAheadLog load(Path path, boolean create) throws IOException {
        FileChannel file = create
                ? FileChannel.open(path, CREATE_NEW, READ, WRITE)
                : FileChannel.open(path, READ, WRITE);
        WriteAheadLog log = new WriteAheadLog(file);
        try {
            log.lockFile(path);
            if (create) {
                log.writeFully(0, ByteBuffer.allocate(HEADER_BYTES).putLong(MAGIC).flip());
            } else {
                log.validateAndRepairTail();
            }
            return log;
        } catch (IOException | RuntimeException failure) {
            log.closeAfterFailure(failure);
            throw failure;
        }
    }

    private void lockFile(Path path) throws IOException {
        try {
            if (file.tryLock() == null) {
                throw new IOException("日志已被其他进程占用 " + path);
            }
        } catch (OverlappingFileLockException e) {
            throw new IOException("日志已在当前进程打开 " + path, e);
        }
    }

    /** 返回记录起始字节位置作为 LSN。只有刷盘成功才允许调用方修改页面。 */
    public synchronized long append(LogRecord record) throws IOException {
        ensureOpen();
        byte[] body = record.encode();
        ByteBuffer bytes = ByteBuffer.allocate(PREFIX_BYTES + body.length);
        bytes.putInt(body.length).putInt(~body.length).putInt(checksum(body)).put(body).flip();
        long lsn = end;
        try {
            if (file.size() != end) {
                throw new IOException("预写日志长度发生了意外变化");
            }
            writeFully(lsn, bytes);
        } catch (IOException failure) {
            // 未知位置可能已写入部分数据，必须重新打开并校验，禁止继续追加。
            closeAfterFailure(failure);
            throw failure;
        }
        end += bytes.limit();
        return lsn;
    }

    /** 下一条日志的起始偏移量，恢复时只需保存位置，无需将整条日志常驻内存。 */
    public synchronized long position() throws IOException {
        ensureOpen();
        return cursor;
    }

    /** 按已知的日志位置读取，保留顺序扫描的进度。 */
    public synchronized LogRecord readAt(long lsn) throws IOException {
        ensureOpen();
        if (lsn < HEADER_BYTES || lsn >= end) {
            throw new IOException("日志位置越界 " + lsn);
        }
        long saved = cursor;
        try {
            cursor = lsn;
            LogRecord record = readRecord();
            if (record == null) {
                throw new EOFException("日志记录不完整，位置 " + lsn);
            }
            return record;
        } finally {
            cursor = saved;
        }
    }

    public synchronized void rewind() throws IOException {
        ensureOpen();
        cursor = HEADER_BYTES;
    }

    /** 顺序读取一条日志。到达末尾时返回 null。 */
    public synchronized LogRecord next() throws IOException {
        ensureOpen();
        return readRecord();
    }

    private void validateAndRepairTail() throws IOException {
        if (readFully(0, HEADER_BYTES).getLong() != MAGIC) {
            throw new IOException("预写日志标识或版本无效");
        }
        end = file.size();
        while (cursor < end) {
            // 仅修剪最后一条未写完的记录。完整记录的校验错误必须报告给调用方。
            if (readRecord() == null) {
                file.truncate(cursor);
                file.force(true);
                end = cursor;
                break;
            }
        }
        cursor = HEADER_BYTES;
    }

    private LogRecord readRecord() throws IOException {
        long remaining = end - cursor;
        if (remaining < PREFIX_BYTES) {
            return null;
        }
        ByteBuffer prefix = readFully(cursor, PREFIX_BYTES);
        int length = prefix.getInt();
        int inverted = prefix.getInt();
        int expected = prefix.getInt();
        if (length != ~inverted || length < LogRecord.METADATA_BYTES || length > LogRecord.MAX_BYTES) {
            throw new IOException("日志长度校验失败，位置 " + cursor);
        }
        if (remaining - PREFIX_BYTES < length) {
            return null;
        }
        byte[] body = readFully(cursor + PREFIX_BYTES, length).array();
        if (checksum(body) != expected) {
            throw new IOException("日志 CRC32C 校验失败，位置 " + cursor);
        }
        LogRecord record = LogRecord.decode(body);
        cursor += PREFIX_BYTES + length;
        return record;
    }

    private static int checksum(byte[] bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    private ByteBuffer readFully(long position, int size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining()) {
            if (file.read(buffer, position + buffer.position()) < 0) {
                throw new EOFException("预写日志意外结束，位置 " + position);
            }
        }
        return buffer.flip();
    }

    private void writeFully(long position, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            file.write(buffer, position + buffer.position());
        }
        file.force(true);
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!file.isOpen()) {
            throw new ClosedChannelException();
        }
    }

    private void closeAfterFailure(Exception failure) {
        try {
            file.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        file.close();
    }
}
