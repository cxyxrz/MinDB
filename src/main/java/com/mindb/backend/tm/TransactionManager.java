package com.mindb.backend.tm;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;

/** 持久化事务编号和状态。由上层协调数据恢复和版本可见性。 */
public interface TransactionManager extends Closeable {
    /** 系统事务始终视为已提交，不占用文件中的状态字节。 */
    long SUPER_XID = 0;

    enum Status {
        ACTIVE(0),
        COMMITTED(1),
        ABORTED(2);

        final byte code;

        Status(int code) {
            this.code = (byte) code;
        }

        static Status decode(byte code) throws IOException {
            for (Status status : values()) {
                if (status.code == code) {
                    return status;
                }
            }
            throw new IOException("非法事务状态字节 " + code);
        }
    }

    /** 传入完整的 .xid 文件路径，已有文件不会被覆盖。 */
    static TransactionManager create(Path xidFile) throws IOException {
        return TransactionManagerImpl.load(xidFile, true);
    }

    /** 打开已有文件，保留 ACTIVE 状态供恢复模块处理。 */
    static TransactionManager open(Path xidFile) throws IOException {
        return TransactionManagerImpl.load(xidFile, false);
    }

    /** 分配从 1 开始递增的事务编号，持久化后返回。 */
    long begin() throws IOException;

    /** 重复提交同一事务是安全的。已中止的事务不能提交。 */
    void commit(long xid) throws IOException;

    /** 重复中止同一事务是安全的。已提交的事务不能中止。 */
    void abort(long xid) throws IOException;

    /** 最大已分配事务号，包含尚未写入 WAL 的事务。 */
    long lastXid() throws IOException;

    Status status(long xid) throws IOException;

    default boolean isActive(long xid) throws IOException {
        return status(xid) == Status.ACTIVE;
    }

    default boolean isCommitted(long xid) throws IOException {
        return status(xid) == Status.COMMITTED;
    }

    default boolean isAborted(long xid) throws IOException {
        return status(xid) == Status.ABORTED;
    }
}
