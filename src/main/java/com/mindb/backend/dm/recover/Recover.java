package com.mindb.backend.dm.recover;

import com.mindb.backend.dm.logger.LogRecord;
import com.mindb.backend.dm.logger.WriteAheadLog;
import com.mindb.backend.dm.page.Page;
import com.mindb.backend.tm.TransactionManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/**
 * 只在启动阶段使用，调用方独占数据文件和 WAL，且尚未对外提供页面。
 * 直接覆盖日志指定的字节，不经过 Page.write，避免恢复产生新的日志。
 */
public final class Recover {
    private final FileChannel data;
    private final WriteAheadLog wal;
    private final Set<Long> uncommitted = new HashSet<>();
    private final ArrayDeque<Long> undoPositions = new ArrayDeque<>();

    private Recover(FileChannel data, WriteAheadLog wal) {
        this.data = data;
        this.wal = wal;
    }

    /** 没有事务文件时，只允许恢复系统事务。 */
    public static void run(FileChannel data, WriteAheadLog wal, TransactionManager tm) throws IOException {
        Recover recovery = new Recover(data, wal);
        if (tm == null) {
            recovery.restore(0);
            return;
        }
        // TM 的 begin、commit 和 abort 也在此对象上同步，恢复过程中状态必须稳定。
        synchronized (tm) {
            long last = tm.lastXid();
            for (long xid = 1; xid <= last; xid++) {
                if (!tm.isCommitted(xid)) {
                    recovery.uncommitted.add(xid);
                }
            }
            recovery.restore(last);
            // 即使刚 begin 就退出，事务也必须在启动后结束。abort 对已中止事务幂等。
            for (long xid : recovery.uncommitted) {
                tm.abort(xid);
            }
        }
    }

    private void restore(long lastXid) throws IOException {
        analyze(lastXid);
        undo();
        redo();
        // 数据先持久化，再变更活动事务状态。若中途退出，下次启动可重复整个流程。
        data.force(true);
    }

    /** 写盘前验证事务号、页号以及旧版数据文件中未被 WAL 覆盖的前缀。 */
    private void analyze(long lastXid) throws IOException {
        long size = data.size();
        long completePages = size / Page.SIZE;
        long available = completePages;
        long highestUpdate = 0;
        boolean hasAllocation = false;
        wal.rewind();
        while (true) {
            long position = wal.position();
            LogRecord record = wal.next();
            if (record == null) {
                break;
            }
            if (record.xid() > lastXid) {
                throw new IOException("WAL 引用了未知事务 " + record.xid() + "，请检查配套的 .xid 文件");
            }
            int page = record.pageNumber();
            if (record.type() == LogRecord.Type.ALLOCATE) {
                if (!hasAllocation) {
                    // 旧库接入 WAL 前就存在的页只能依靠原文件保留。
                    available = (long) page - 1;
                    if (available > completePages || highestUpdate > available) {
                        throw new IOException("数据文件缺少旧页面或日志分配顺序无效");
                    }
                    hasAllocation = true;
                }
                // 追加数据文件失败后，重试可能再次为同一尾页写入分配日志。
                if (page != available + 1 && page != available) {
                    throw new IOException("日志中的页面分配不连续，页号 " + page);
                }
                available = page;
            } else {
                if (page > available) {
                    throw new IOException("日志引用尚未分配的页面 " + page);
                }
                highestUpdate = Math.max(highestUpdate, page);
                if (uncommitted.contains(record.xid())) {
                    undoPositions.push(position);
                }
            }
        }
        if (size > available * Page.SIZE) {
            throw new IOException("文件尾部存在无法由日志解释的页面或残页");
        }
    }

    private void undo() throws IOException {
        while (!undoPositions.isEmpty()) {
            LogRecord record = wal.readAt(undoPositions.pop());
            overwrite(record, ByteBuffer.wrap(record.before()));
        }
    }

    private void redo() throws IOException {
        wal.rewind();
        for (LogRecord record = wal.next(); record != null; record = wal.next()) {
            if (uncommitted.contains(record.xid())) {
                continue;
            }
            // 按日志顺序覆盖，保留后来已提交的重叠修改。新页未写入的部分补零。
            ByteBuffer bytes = record.type() == LogRecord.Type.ALLOCATE
                    ? ByteBuffer.allocate(Page.SIZE).put(record.after()).rewind()
                    : ByteBuffer.wrap(record.after());
            overwrite(record, bytes);
        }
    }

    private void overwrite(LogRecord record, ByteBuffer bytes) throws IOException {
        long start = (long) (record.pageNumber() - 1) * Page.SIZE + record.offset();
        while (bytes.hasRemaining()) {
            data.write(bytes, start + bytes.position());
        }
    }
}
