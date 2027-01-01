package com.mindb.backend.dm.dataitem;

import com.mindb.backend.dm.page.Page;
import com.mindb.backend.dm.page.PageCache;
import com.mindb.backend.tm.TransactionManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 追加式记录页。页头为 6 字节格式标记和 2 字节大端的首个空闲偏移量。 */
public final class DataPage {
    private static final byte[] MAGIC = "MINDI1".getBytes(StandardCharsets.US_ASCII);
    public static final int HEADER_SIZE = MAGIC.length + Short.BYTES;

    private DataPage() {}

    public static int create(PageCache cache) throws IOException {
        byte[] header = ByteBuffer.allocate(HEADER_SIZE)
                .put(MAGIC).putShort((short) HEADER_SIZE).array();
        return cache.newPage(header);
    }

    /** 可直接传给 PageIndex.rebuild。旧版裸页和其他类型的页不参与选页。 */
    public static int freeSpace(Page page) throws IOException {
        int end = readEnd(page);
        return end == 0 ? 0 : Page.SIZE - end;
    }

    static int end(Page page) throws IOException {
        int end = readEnd(page);
        if (end == 0) {
            throw new IOException("不是记录页，页号 " + page.number());
        }
        return end;
    }

    private static int readEnd(Page page) throws IOException {
        byte[] header = page.read(0, HEADER_SIZE);
        if (!Arrays.equals(header, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
            return 0;
        }
        int end = Short.toUnsignedInt(ByteBuffer.wrap(header).getShort(MAGIC.length));
        if (end < HEADER_SIZE || end > Page.SIZE) {
            throw new IOException("空闲偏移量越界，页号 " + page.number());
        }
        return end;
    }

    /**
     * 持有页锁时调用。先写无效记录头，再公布新边界。两步均属于系统事务。
     * 若中途退出，旧边界外的字节会在下次插入时覆盖，已公布的记录则始终有长度。
     */
    static int reserve(Page page, byte[] invalidHeader, int length) throws IOException {
        int offset = end(page);
        int next = offset + invalidHeader.length + length;
        if (next > Page.SIZE) {
            throw new IllegalStateException("页面剩余空间不足，页号 " + page.number());
        }
        page.write(TransactionManager.SUPER_XID, offset, invalidHeader);
        byte[] boundary = ByteBuffer.allocate(Short.BYTES).putShort((short) next).array();
        page.write(TransactionManager.SUPER_XID, MAGIC.length, boundary);
        return offset;
    }
}
