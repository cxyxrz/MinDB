package com.mindb.backend.dm.dataitem;

import com.mindb.backend.dm.page.Page;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * 一条记录的页内视图。借用调用方的 Page，使用完所有记录后由调用方关闭该页。
 * 记录布局为 [有效标记 1 B][数据长度 2 B][数据 N B]，长度不包括记录头。
 */
public final class DataItem {
    private static final byte INVALID = 0;
    private static final byte VALID = 1;
    public static final int HEADER_SIZE = Byte.BYTES + Short.BYTES;
    public static final int MAX_PAYLOAD = Page.SIZE - DataPage.HEADER_SIZE - HEADER_SIZE;

    private final Page page;
    private final int offset;
    private final int length;

    private DataItem(Page page, int offset, int length) {
        this.page = page;
        this.offset = offset;
        this.length = length;
    }

    /** 传给 PageIndex.reserve 的总字节数。允许存储空字节串。 */
    public static int storageSize(int length) {
        if (length < 0 || length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("数据长度超出单页容量 " + length);
        }
        return HEADER_SIZE + length;
    }

    /** 先分配不会被事务回滚的物理位置，再由调用方事务一次写入有效标记、长度和内容。 */
    public static DataItem insert(Page page, long xid, byte[] data) throws IOException {
        if (xid < 0) {
            throw new IllegalArgumentException("事务号不能为负数");
        }
        int size = storageSize(data.length);
        byte[] placeholder = ByteBuffer.allocate(HEADER_SIZE)
                .put(INVALID).putShort((short) data.length).array();
        byte[] record = ByteBuffer.allocate(size)
                .put(VALID).putShort((short) data.length).put(data).array();
        return page.withLock(() -> {
            int offset = DataPage.reserve(page, placeholder, data.length);
            page.write(xid, offset, record);
            return new DataItem(page, offset, data.length);
        });
    }

    /** 高 32 位是页号，低 32 位是记录头在页内的偏移量。 */
    public long uid() {
        return ((long) page.number() << 32) | offset;
    }

    public static int pageNumber(long uid) {
        int number = (int) (uid >>> 32);
        int offset = (int) uid;
        if (number < 1 || offset < DataPage.HEADER_SIZE || offset > Page.SIZE - HEADER_SIZE) {
            throw new IllegalArgumentException("无效的记录 UID " + uid);
        }
        return number;
    }

    /** 沿记录边界查找，防止把数据内容误认成记录头。失效记录和未分配的位置返回空。 */
    public static Optional<DataItem> open(Page page, long uid) throws IOException {
        if (pageNumber(uid) != page.number()) {
            throw new IllegalArgumentException("UID 与页号不匹配");
        }
        int target = (int) uid;
        return page.withLock(() -> {
            int end = DataPage.end(page);
            if (target >= end) {
                return Optional.empty();
            }
            ByteBuffer bytes = ByteBuffer.wrap(page.read(0, end));
            int offset = DataPage.HEADER_SIZE;
            while (offset <= target) {
                if (end - offset < HEADER_SIZE) {
                    throw new IOException("记录头不完整，偏移量 " + offset);
                }
                byte flag = bytes.get(offset);
                int length = Short.toUnsignedInt(bytes.getShort(offset + 1));
                int next = offset + HEADER_SIZE + length;
                if ((flag != INVALID && flag != VALID) || next > end) {
                    throw new IOException("记录标记或长度损坏，偏移量 " + offset);
                }
                if (offset == target) {
                    return flag == VALID ? Optional.of(new DataItem(page, offset, length)) : Optional.empty();
                }
                offset = next;
            }
            throw new IllegalArgumentException("UID 未指向记录起点");
        });
    }

    public boolean isValid() throws IOException {
        ByteBuffer header = ByteBuffer.wrap(page.read(offset, HEADER_SIZE));
        byte flag = header.get();
        if ((flag != VALID && flag != INVALID) || Short.toUnsignedInt(header.getShort()) != length) {
            throw new IOException("记录头损坏，偏移量 " + offset);
        }
        return flag == VALID;
    }

    private void ensureValid() throws IOException {
        if (!isValid()) {
            throw new IllegalStateException("记录已经失效，UID " + uid());
        }
    }

    /** 返回数据快照，调用方不能通过修改数组绕过 WAL。 */
    public byte[] read() throws IOException {
        return page.withLock(() -> {
            ensureValid();
            return page.read(offset + HEADER_SIZE, length);
        });
    }

    /** 原地更新只接受等长内容，防止改变相邻记录的位置。 */
    public void update(long xid, byte[] data) throws IOException {
        if (data.length != length || xid < 0) {
            throw new IllegalArgumentException("更新要求事务号非负且数据长度为 " + length);
        }
        page.withLock(() -> {
            ensureValid();
            page.write(xid, offset + HEADER_SIZE, data);
            return null;
        });
    }

    /** 只清除有效标记，保留长度和已分配位置。重复调用返回 false。 */
    public boolean invalidate(long xid) throws IOException {
        return page.withLock(() -> {
            if (!isValid()) {
                return false;
            }
            page.write(xid, offset, new byte[] {INVALID});
            return true;
        });
    }
}
