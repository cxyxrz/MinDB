package com.mindb.backend.dm.pageindex;

import com.mindb.backend.dm.page.Page;
import com.mindb.backend.dm.page.PageCache;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * DM 的内存空闲空间索引。每个数据库共享一个实例，按可连续写入的字节数选页。
 * 索引只管理页号，不持有页面引用，也不在索引锁内做磁盘 I/O。
 */
public final class PageIndex {
    private static final int RESERVED = -1;

    // 相同剩余空间的页按登记顺序轮转。反向表用于更新时移除旧位置。
    private final NavigableMap<Integer, LinkedHashSet<Integer>> pagesBySpace = new TreeMap<>();
    private final Map<Integer, Integer> spaceByPage = new HashMap<>();

    @FunctionalInterface
    public interface SpaceReader {
        /** 根据页格式读取可用字节数。满页或非数据页返回 0。 */
        int freeSpace(Page page) throws IOException;
    }

    /** 在 PageCache 完成恢复之后、接受写入之前调用。每次仅借用一页。 */
    public static PageIndex rebuild(PageCache cache, SpaceReader reader) throws IOException {
        Objects.requireNonNull(reader);
        PageIndex index = new PageIndex();
        int count = cache.pageCount();
        for (int i = 0; i < count; i++) {
            try (Page page = cache.getPage(i + 1)) {
                index.update(page.number(), reader.freeSpace(page));
            }
        }
        return index;
    }

    /** 登记新页或修正已有页。满页退出索引，占用中的页只能通过对应的 Reservation 归还。 */
    public synchronized void update(int pageNumber, int freeSpace) {
        if (pageNumber < 1) {
            throw new IllegalArgumentException("页号必须为正数");
        }
        checkSpace(freeSpace);
        int previous = spaceByPage.getOrDefault(pageNumber, 0);
        if (previous == RESERVED) {
            throw new IllegalStateException("页面已被占用，页号 " + pageNumber);
        }
        if (previous == freeSpace) {
            return;
        }
        if (previous > 0) {
            removeFromBucket(pageNumber, previous);
        }
        register(pageNumber, freeSpace);
    }

    /** 原子地取走空间足够且剩余空间最小的一页。无候选页时由上层决定是否分配新页。 */
    public synchronized Optional<Reservation> reserve(int required) {
        if (required < 1 || required > Page.SIZE) {
            throw new IllegalArgumentException("申请字节数应在 1 到 " + Page.SIZE + " 之间");
        }
        var bucket = pagesBySpace.ceilingEntry(required);
        if (bucket == null) {
            return Optional.empty();
        }
        int pageNumber = bucket.getValue().getFirst();
        int freeSpace = bucket.getKey();
        removeFromBucket(pageNumber, freeSpace);
        spaceByPage.put(pageNumber, RESERVED);
        return Optional.of(new Reservation(pageNumber, freeSpace));
    }

    private static void checkSpace(int freeSpace) {
        if (freeSpace < 0 || freeSpace > Page.SIZE) {
            throw new IllegalArgumentException("页面可用字节数超出范围 " + freeSpace);
        }
    }

    private void removeFromBucket(int pageNumber, int freeSpace) {
        var bucket = pagesBySpace.get(freeSpace);
        bucket.remove(pageNumber);
        if (bucket.isEmpty()) {
            pagesBySpace.remove(freeSpace);
        }
    }

    private void register(int pageNumber, int freeSpace) {
        if (freeSpace == 0) {
            spaceByPage.remove(pageNumber);
            return;
        }
        pagesBySpace.computeIfAbsent(freeSpace, key -> new LinkedHashSet<>()).add(pageNumber);
        spaceByPage.put(pageNumber, freeSpace);
    }

    /**
     * 一次选页的独占凭证，作用域仅限当前索引。调用方仍需在写入前核对页内实际空间。
     * 页面发生变化后用 finish 归还实际值，未修改页面时可直接关闭。
     */
    public final class Reservation implements AutoCloseable {
        private final int pageNumber;
        private final int freeSpace;
        private boolean returned;

        private Reservation(int pageNumber, int freeSpace) {
            this.pageNumber = pageNumber;
            this.freeSpace = freeSpace;
        }

        public int pageNumber() {
            return pageNumber;
        }

        public int freeSpace() {
            return freeSpace;
        }

        public void finish(int remaining) {
            synchronized (PageIndex.this) {
                if (returned) {
                    throw new IllegalStateException("页面已归还，页号 " + pageNumber);
                }
                checkSpace(remaining);
                register(pageNumber, remaining);
                returned = true;
            }
        }

        @Override
        public void close() {
            synchronized (PageIndex.this) {
                if (!returned) {
                    finish(freeSpace);
                }
            }
        }
    }
}
