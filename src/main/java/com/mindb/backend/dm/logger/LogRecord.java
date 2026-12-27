package com.mindb.backend.dm.logger;

import com.mindb.backend.dm.page.Page;
import com.mindb.backend.tm.TransactionManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * 页的物理修改。新页记录只保存初始化前缀，其余字节补零。
 * 更新记录保存等长的前镜像和后镜像，供后续恢复模块使用。
 */
public record LogRecord(Type type, long xid, int pageNumber, int offset, byte[] before, byte[] after) {
    public enum Type { ALLOCATE, UPDATE }

    static final int METADATA_BYTES = Byte.BYTES + Long.BYTES + 2 * Integer.BYTES;
    static final int MAX_BYTES = METADATA_BYTES + 2 * Page.SIZE;

    public LogRecord {
        Objects.requireNonNull(type);
        if (xid < 0 || pageNumber < 1 || offset < 0 || offset > Page.SIZE - after.length) {
            throw new IllegalArgumentException("事务号或页内范围无效");
        }
        if (type == Type.ALLOCATE) {
            if (xid != TransactionManager.SUPER_XID || offset != 0 || before.length != 0) {
                throw new IllegalArgumentException("新页记录必须属于系统事务且没有前镜像");
            }
        } else if (before.length == 0 || before.length != after.length) {
            throw new IllegalArgumentException("更新前后的字节数必须相同且非零");
        }
        before = before.clone();
        after = after.clone();
    }

    public static LogRecord allocate(int pageNumber, byte[] initial) {
        return new LogRecord(Type.ALLOCATE, TransactionManager.SUPER_XID, pageNumber, 0, new byte[0], initial);
    }

    public static LogRecord update(long xid, int pageNumber, int offset, byte[] before, byte[] after) {
        return new LogRecord(Type.UPDATE, xid, pageNumber, offset, before, after);
    }

    @Override
    public byte[] before() {
        return before.clone();
    }

    @Override
    public byte[] after() {
        return after.clone();
    }

    byte[] encode() {
        // 显式编码类型，不依赖枚举的声明顺序。
        byte kind = (byte) (type == Type.ALLOCATE ? 1 : 2);
        return ByteBuffer.allocate(METADATA_BYTES + before.length + after.length)
                .put(kind).putLong(xid).putInt(pageNumber).putInt(offset)
                .put(before).put(after).array();
    }

    static LogRecord decode(byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        Type type = switch (buffer.get()) {
            case 1 -> Type.ALLOCATE;
            case 2 -> Type.UPDATE;
            default -> throw new IOException("未知的页日志类型");
        };
        long xid = buffer.getLong();
        int page = buffer.getInt();
        int offset = buffer.getInt();
        int oldLength = type == Type.UPDATE ? buffer.remaining() / 2 : 0;
        byte[] before = new byte[oldLength];
        byte[] after = new byte[buffer.remaining() - oldLength];
        buffer.get(before).get(after);
        try {
            return new LogRecord(type, xid, page, offset, before, after);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("页日志内容无效", invalid);
        }
    }
}
