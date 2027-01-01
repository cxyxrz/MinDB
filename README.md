# MinDB

MinDB 是一个用 Java 21 从零实现的关系型数据库学习项目。目前可通过 Java API 持久化事务状态，按 8 KiB 分页读写数据文件，共享缓存中的页面，把修改先写入预写日志（WAL），在重新打开数据库时恢复页面，通过内存索引选择有足够空间的数据页，并按 UID 读写记录。

## 系统架构

箭头从调用方指向它依赖的组件或文件。绿色实线框表示已实现，灰色虚线框表示规划中的模块。

```mermaid
flowchart TD
    SQL["SQL 解析与执行"] --> TBM["TBM · 表管理器"]
    TBM --> VM["VM · 版本管理器"]
    TBM --> IM["IM · 索引管理器"]
    VM --> DM["DM · 数据管理器"]
    IM --> DM
    VM --> TM["TM · 事务管理器"]
    DM --> TM
    TM --> XID[("事务状态 .xid")]
    DM --> DI["DataItem · 数据项"]
    DI --> DP["DataPage · 记录页格式"]
    DI --> P
    DP --> PC
    DP --> P
    DM --> PI["PageIndex · 空闲空间索引"]
    PI -->|重建时逐页读取| PC
    DM --> PC["PageCache · 页面缓存"]
    PC --> R["Recover · 启动恢复"]
    R --> TM
    R --> WAL
    PC --> WAL[("预写日志 .db.log")]
    PC --> DATA[("数据文件 .db")]
    PC --> P["Page · 页面引用"]

    subgraph Common["通用组件"]
        Cache["AbstractCache<br/>引用计数缓存"]
        Slice["SubArray<br/>字节数组视图"]
    end
    PC --> Cache
    P --> Slice

    classDef ready fill:#d1fae5,stroke:#047857,color:#064e3b,stroke-width:2px
    classDef planned fill:#f1f5f9,stroke:#64748b,color:#1e293b,stroke-dasharray:5 4
    class TM,XID,Cache,Slice,PC,P,DATA,WAL,R,PI,DI,DP ready
    class SQL,TBM,VM,IM,DM planned
```

以读取一条记录为例，表管理器将通过索引定位记录，版本管理器根据事务状态判断可见性，数据管理器负责读取记录所在的数据页。页面层已接入以下两个通用组件。

- [AbstractCache](src/main/java/com/mindb/backend/common/AbstractCache.java) 让多个线程共享同一份资源。每次成功调用 `get(key)` 后都要配对调用 `release(key)`，最后一个使用者归还时触发释放。
- [SubArray](src/main/java/com/mindb/backend/common/SubArray.java) 用 `[start, end)` 表示页面内的一段字节。切片与页面共享原数组，通过切片写入的内容会反映在页面上。

## 运行测试

使用 JDK 21 和 Maven 3.9，在终端执行以下命令。

```bash
git clone https://github.com/cxyxrz/MinDB.git
cd MinDB
mvn clean test
```

也可以在 IntelliJ IDEA 中打开 `pom.xml`，将项目 SDK 设为 21，运行整个测试目录，或按组件查看测试用例。

- [TransactionManagerTest](src/test/java/com/mindb/backend/tm/TransactionManagerTest.java) 验证状态持久化、并发分配编号和中断恢复。
- [AbstractCacheTest](src/test/java/com/mindb/backend/common/AbstractCacheTest.java) 验证并发加载、容量限制、失败重试和关闭行为。
- [SubArrayTest](src/test/java/com/mindb/backend/common/SubArrayTest.java) 验证嵌套切片、共享写入和边界检查。
- [PageTest](src/test/java/com/mindb/backend/dm/page/PageTest.java) 和 [PageCacheTest](src/test/java/com/mindb/backend/dm/page/PageCacheTest.java) 验证页边界、并发分配、脏页写回与重启读取。
- [WriteAheadLogTest](src/test/java/com/mindb/backend/dm/logger/WriteAheadLogTest.java) 和 [PageWalTest](src/test/java/com/mindb/backend/dm/page/PageWalTest.java) 验证并发追加、尾部修复、损坏检测和跨进程的落盘顺序。
- [RecoverTest](src/test/java/com/mindb/backend/dm/recover/RecoverTest.java) 验证重叠修改、残页修复、异常文件和重复恢复。
- [PageIndexTest](src/test/java/com/mindb/backend/dm/pageindex/PageIndexTest.java) 验证最小适配选页、并发借用、异常归还和启动恢复后的索引重建。
- [DataItemTest](src/test/java/com/mindb/backend/dm/dataitem/DataItemTest.java) 验证记录布局、UID、页内边界、并发追加、索引联动和中途停机恢复。

## 用 JShell 观察事务状态

运行测试后，在项目根目录启动 JShell。

```bash
jshell --class-path target/classes
```

粘贴下面的代码。示例每次都会创建一个新目录，便于重复运行。

```java
import com.mindb.backend.tm.TransactionManager;
import java.nio.file.Files;

var file = Files.createTempDirectory("mindb-").resolve("demo.xid");
try (var tm = TransactionManager.create(file)) {
    long first = tm.begin();
    long second = tm.begin();
    tm.commit(first);
    tm.abort(second);
}

try (var tm = TransactionManager.open(file)) {
    System.out.println(tm.status(1));
    System.out.println(tm.status(2));
    long third = tm.begin();
    System.out.println(third + " " + tm.status(third));
    tm.commit(third);
}
```

重新打开文件后，前两个事务保留各自的状态，新事务从编号 3 继续。

```text
COMMITTED
ABORTED
3 ACTIVE
```

## 用 JShell 读写数据页

在上面的 JShell 会话中运行以下代码。示例创建一个临时数据库文件，写入第一页，然后重新打开文件读取相同的字节。

```java
import com.mindb.backend.dm.page.PageCache;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

var db = Files.createTempDirectory("mindb-pages-").resolve("demo.db");
var message = "你好，MinDB".getBytes(StandardCharsets.UTF_8);
try (var cache = PageCache.create(db, 16)) {
    int number = cache.newPage();
    try (var page = cache.getPage(number)) {
        page.write(0, message);
    }
}

try (var cache = PageCache.open(db, 16);
     var page = cache.getPage(1)) {
    System.out.println(new String(page.read(0, message.length), StandardCharsets.UTF_8));
}
```

输出为 `你好，MinDB`。每页占 8192 字节，页号从 1 开始，文件偏移量为 `(页号 - 1) × 8192`。

- [PageCache](src/main/java/com/mindb/backend/dm/page/PageCache.java) 的容量按同时借用的不同页数计算。示例最多允许借用 16 个不同的页，容量为 0 时不限页数。缓存已满时，申请其他页会抛出 `IllegalStateException`。
- [Page](src/main/java/com/mindb/backend/dm/page/Page.java) 的每个引用都要单独关闭。同一页的引用共享内容，`read()` 返回快照，`write()` 自动标记脏页。最后一个引用归还时，缓存将脏页写回文件。可用 `flush()` 提前刷盘。

## 预写日志（WAL）

[PageCache](src/main/java/com/mindb/backend/dm/page/PageCache.java) 为 `demo.db` 管理同目录的 `demo.db.log`。仅当 WAL 和事务文件都不存在时，才将页边界完整的旧文件作为起点新建 WAL。存在事务文件但缺少 WAL 时会拒绝打开。移动数据库时应一并保留这三个文件。

每次非空写入都先在页锁内取得修改前后的字节，再调用 [WriteAheadLog.append](src/main/java/com/mindb/backend/dm/logger/WriteAheadLog.java)。日志追加并执行 `force(true)` 成功后，页面才会改变并标脏。新建页也先记录初始化内容，再写数据文件。每条记录同步刷盘，日志按追加顺序保留，当前版本没有检查点和日志回收。

### 查看一笔跨页转账

在 JShell 中执行以下代码。事务管理器维护事务状态，调用方将同一个 XID 传给两个页面。原有的 `write(offset, data)` 使用系统事务 0，普通事务使用 `write(xid, offset, data)`。

```java
import com.mindb.backend.dm.logger.WriteAheadLog;
import com.mindb.backend.dm.page.PageCache;
import com.mindb.backend.tm.TransactionManager;
import java.nio.ByteBuffer;
import java.nio.file.Files;

byte[] amount(int value) { return ByteBuffer.allocate(4).putInt(value).array(); }
var bank = Files.createTempDirectory("mindb-bank-");
try (var tm = TransactionManager.create(bank.resolve("bank.xid"));
     var cache = PageCache.create(bank.resolve("bank.db"), 2);
     var from = cache.getPage(cache.newPage(amount(1000)));
     var to = cache.getPage(cache.newPage(amount(1000)))) {
    long xid = tm.begin();
    from.write(xid, 0, amount(900));
    to.write(xid, 0, amount(1100));
    tm.commit(xid);
}
try (var log = WriteAheadLog.open(bank.resolve("bank.db.log"))) {
    for (var entry = log.next(); entry != null; entry = log.next()) {
        int value = ByteBuffer.wrap(entry.after()).getInt();
        System.out.printf("%s xid=%d page=%d value=%d%n",
                entry.type(), entry.xid(), entry.pageNumber(), value);
    }
}
```

```text
ALLOCATE xid=0 page=1 value=1000
ALLOCATE xid=0 page=2 value=1000
UPDATE xid=1 page=1 value=900
UPDATE xid=1 page=2 value=1100
```

[PageWalTest](src/test/java/com/mindb/backend/dm/page/PageWalTest.java) 在独立 JVM 中只刷出第一页就退出，模拟转账中断。两次实验的磁盘内容相同，恢复结果由事务状态决定。

| 退出前的事务状态 | 恢复前的余额 | 重新打开后的余额 | 恢复后的事务状态 |
| --- | --- | --- | --- |
| COMMITTED | 900 / 1000 | 900 / 1100 | COMMITTED |
| ACTIVE | 900 / 1000 | 1000 / 1000 | ABORTED |

### 文件格式与校验

`.log` 以 8 字节标识 `MINWAL01` 开头。每条记录起始位置就是日志序号（LSN），多字节数值按大端序存储。

| 字段 | 大小 | 用途 |
| --- | --- | --- |
| 正文长度、长度按位取反 | 各 4 字节 | 验证边界并限制读取大小 |
| CRC32C | 4 字节 | 检查正文是否损坏 |
| 类型、XID、页号、页内偏移 | 1 + 8 + 4 + 4 字节 | 定位修改及所属事务 |
| 数据 | 可变 | 新页保存初始化前缀，余下字节补零。更新依次保存等长的旧值和新值 |

[LogRecord](src/main/java/com/mindb/backend/dm/logger/LogRecord.java) 负责记录编解码。`next()` 顺序读取，`rewind()` 将读游标重置到第一条日志。打开日志时会顺序校验，截去末尾未写完的记录。若文件标识、完整记录的长度校验或 CRC32C 不匹配，打开操作会报错并保留原文件。

## 启动恢复（Recover）

打开 `bank.db` 时，`PageCache.open(path, maxPages)` 会先锁定数据文件和 `bank.db.log`，再读取同目录的 `bank.xid`。如果已经打开配套的事务管理器，使用 `PageCache.open(path, maxPages, tm)`。调用方负责关闭传入的 TM。**在开启新事务之前完成恢复**，因为启动时所有遗留的 `ACTIVE` 事务都会中止，包括没有写入日志的事务。

[Recover](src/main/java/com/mindb/backend/dm/recover/Recover.java) 按以下顺序恢复页面。

1. **分析**。检查事务号、页号和分配顺序，保存未提交更新的日志位置。遇到未知事务或无法补全的缺页时，先报错再退出，保留数据文件。
2. **撤销**。按日志逆序写回 `ACTIVE` 和 `ABORTED` 更新的旧值。一个事务连续写入同一位置时，最后退回到首次修改前的值。
3. **重做**。按日志正序重建系统分配的页面，重放系统事务和已提交事务的新值。这样能保留后来覆盖相同字节的已提交修改。
4. **刷盘**。数据文件同步成功后，再将遗留的活动事务标记为 `ABORTED`。恢复直接写入数据文件，不追加 WAL。中途退出后可以重新执行。

继续使用上面 JShell 的 `bank` 目录。在已提交的 900 元余额上写入 700 元，刷盘后让事务保持活动状态，再打开一次数据库。

```java
try (var tm = TransactionManager.open(bank.resolve("bank.xid"));
     var cache = PageCache.open(bank.resolve("bank.db"), 1, tm);
     var page = cache.getPage(1)) {
    page.write(tm.begin(), 0, amount(700));
    page.flush();
}
System.out.println(ByteBuffer.wrap(Files.readAllBytes(bank.resolve("bank.db"))).getInt());
try (var tm = TransactionManager.open(bank.resolve("bank.xid"));
     var cache = PageCache.open(bank.resolve("bank.db"), 1, tm);
     var page = cache.getPage(1)) {
    System.out.println(ByteBuffer.wrap(page.read(0, 4)).getInt());
    System.out.println(tm.status(tm.lastXid()));
}
```

```text
700
900
ABORTED
```

当前每次打开都会扫描完整的事务文件与 WAL。恢复只处理启动时的物理字节修改，运行中的 `tm.abort(xid)` 仍只改变事务状态。并发事务间的读写隔离留给 VM。

## 页面空闲空间索引（PageIndex）

[PageIndex](src/main/java/com/mindb/backend/dm/pageindex/PageIndex.java) 帮 DM 回答一个问题——要插入一条占用 500 字节的记录，哪一页能放下它？这里的大小要包含记录头。IM 的 B+ 树则用于按字段值查找已有记录。

假设第 1 到 5 页依次剩余 100、200、300、800、1200 字节。在项目目录运行 `jshell --class-path target/classes`，用下面的例子模拟两次选页。

```java
import com.mindb.backend.dm.pageindex.PageIndex;

var index = new PageIndex();
int[] spaces = {100, 200, 300, 800, 1200};
for (int i = 0; i < spaces.length; i++) {
    index.update(i + 1, spaces[i]);
}
try (var slot = index.reserve(500).orElseThrow()) {
    System.out.println("第一次选中第 " + slot.pageNumber() + " 页");
    // 模拟写入。实际写入后应从页头重新读取剩余空间。
    slot.finish(slot.freeSpace() - 500);
}
try (var slot = index.reserve(500).orElseThrow()) {
    System.out.println("第二次选中第 " + slot.pageNumber() + " 页");
}
```

```text
第一次选中第 4 页
第二次选中第 5 页
```

1. `update` 登记每页可连续写入的字节数。反向表按页号找到旧值，更新时移除旧位置。剩余空间为 0 的页不再参与选页。
2. `reserve` 用 `TreeMap.ceilingEntry(500)` 找到大于等于 500 的最小键 800。同一键下的页按登记顺序取出。查询耗时为 O(log K)，K 是不同剩余空间值的数量。找不到时返回 `Optional.empty()`，由上层决定是否分配新页。
3. 选中的第 4 页暂时退出候选集，其他线程无法通过同一个索引再次借到它。调用方通过 `PageCache` 获取页面并核对实际空间。写入后调用 `finish(300)`，第 4 页回到 300 字节这一组。第二次申请 500 字节时只剩第 5 页合适。
4. 如果页面未修改，退出 `try` 会自动按原值归还。若异常发生在页面已修改之后，要用 `finish` 报告实际值。索引锁只保护选页和归还，磁盘读写在锁外完成。

索引只保存在内存里。重启时，先由 `PageCache.open` 完成恢复，再由上层在开放写入前调用 `PageIndex.rebuild(cache, reader)`。每次只借用一页，`reader` 按页格式返回可用字节数，遇到非数据页或满页返回 0。记录页使用 `DataPage::freeSpace` 作为读取规则，缺少 `MINDI1` 格式标记的裸页会跳过。

## 数据项（DataItem）

[DataPage](src/main/java/com/mindb/backend/dm/dataitem/DataPage.java) 定义记录页格式，[DataItem](src/main/java/com/mindb/backend/dm/dataitem/DataItem.java) 表示其中一条记录。下图展示第 1 页刚写入“张三”时的内容，偏移从 0 开始，数字采用大端序。

```text
字节范围       0..5     6..7     8      9..10      11..16      17..8191
             ┌────────┬───────┬──────┬──────────┬───────────┬────────────┐
             │ MINDI1 │  17   │  1   │    6     │   张三    │  8175 B    │
             └────────┴───────┴──────┴──────────┴───────────┴────────────┘
               格式标记  空闲起点  有效位  内容字节数  UTF-8 内容    连续空闲区
             └─── 8 B 页头 ───┘└───────── 9 B 数据项 ─────────┘
```

每条记录占用 3 字节记录头和 N 字节内容。空页最多装下 8181 字节内容，允许长度为 0 的记录。UID 的高 32 位存页号，低 32 位存记录头偏移。这里的 UID 为 `(1L << 32) | 8`，即 `4294967304`。打开记录时会从页头之后逐条检查边界，避免把内容中的字节当成另一条记录。

在项目目录运行 `jshell --class-path target/classes`，试着插入“张三”，将其更新为同样占 6 字节的“李四”，再关闭数据库并按 UID 读取。示例使用系统事务。

```java
import com.mindb.backend.dm.dataitem.*;
import com.mindb.backend.dm.page.PageCache;
import com.mindb.backend.dm.pageindex.PageIndex;
import java.nio.file.Files;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.mindb.backend.tm.TransactionManager.SUPER_XID;

var db = Files.createTempDirectory("mindb-item-").resolve("demo.db");
long uid = 0;
try (var cache = PageCache.create(db, 1)) {
    DataPage.create(cache);
    var index = PageIndex.rebuild(cache, DataPage::freeSpace);
    byte[] data = "张三".getBytes(UTF_8);
    try (var slot = index.reserve(DataItem.storageSize(data.length)).orElseThrow();
         var page = cache.getPage(slot.pageNumber())) {
        try {
            var item = DataItem.insert(page, SUPER_XID, data);
            uid = item.uid();
            System.out.println(uid + " " + new String(item.read(), UTF_8));
            item.update(SUPER_XID, "李四".getBytes(UTF_8));
        } finally {
            slot.finish(DataPage.freeSpace(page));
        }
    }
}
try (var cache = PageCache.open(db, 1);
     var page = cache.getPage(DataItem.pageNumber(uid))) {
    var item = DataItem.open(page, uid).orElseThrow();
    System.out.println(new String(item.read(), UTF_8));
    System.out.println(DataPage.freeSpace(page));
}
```

```text
4294967304 张三
李四
8175
```

### 插入、更新和恢复

- `Page.withLock` 让同一页的所有引用共用一把锁。每次插入先用系统事务写入标记为 0 的记录头并保留长度，然后更新页头的空闲起点，最后用调用方事务一次写入有效标记 1、长度和内容。三次写入均经过 WAL。
- 如果在更新空闲起点前停机，下一次插入可覆盖这段未分配空间。如果空闲起点已推进，恢复会保留物理位置。未提交的插入恢复后标记为 0，仍可根据长度跳过它，找到后续已提交的记录。
- `read()` 返回副本，`update` 只支持等字节数覆盖。需要改变长度时由上层插入新记录并更新引用。`invalidate` 只清除有效位，暂不回收空间。`open` 对失效记录返回空，旧引用也无法再读写它。
- 持有记录期间保持借用的 `Page` 打开。插入后即使发生异常，也要在关闭页前按实际剩余空间归还索引。启动恢复后由调用方重建索引，自动选页和扩页将由 DataManager 统一处理。
- 使用普通事务时由调用方管理 XID。有效位只描述物理记录状态，事务中止后的字节撤销发生在启动恢复时，运行中的事务可见性由后续 VM 处理。

## 事务管理器的工作方式

[TransactionManager](src/main/java/com/mindb/backend/tm/TransactionManager.java) 定义对外接口，[TransactionManagerImpl](src/main/java/com/mindb/backend/tm/TransactionManagerImpl.java) 通过 Java NIO 读写事务文件。

| 操作 | 行为 |
| --- | --- |
| `create(path)` / `open(path)` | 创建新文件或打开已有文件。传入完整路径，父目录需已存在。 |
| `begin()` | 分配从 1 开始递增的事务编号（XID），写入 `ACTIVE` 后返回编号。 |
| `commit(xid)` / `abort(xid)` | 将活动事务标为 `COMMITTED` 或 `ABORTED`。重复执行同一操作是安全的，切换已结束的状态会抛出 `IllegalStateException`。 |
| `status(xid)` | 读取状态，也可以用 `isActive`、`isCommitted`、`isAborted` 判断。 |
| `close()` | 关闭文件并释放文件锁。推荐使用示例中的 try-with-resources。 |

### 文件布局

`.xid` 文件头用 8 字节大端序整数记录已分配的最大 XID。每个普通事务占用 1 字节，偏移量为 `8 + (xid - 1)`。系统事务 `XID = 0` 始终视为已提交，不占用状态字节。

例如，在上面的示例打印出 `3 ACTIVE` 时，文件共 11 字节。

| 字节偏移 | 十六进制内容 | 含义 |
| --- | --- | --- |
| 0–7 | `00 00 00 00 00 00 00 03` | 最大 XID 为 3 |
| 8 | `01` | 事务 1 已提交 |
| 9 | `02` | 事务 2 已中止 |
| 10 | `00` | 事务 3 正在执行 |

### 并发与恢复

同一实例通过对象锁串行处理编号分配和状态变更。打开文件时会申请独占文件锁。同一事务遇到并发提交与中止时，只有一个操作能决定最终状态。

`begin()` 先追加并刷盘一个 `ACTIVE` 字节，再更新文件头并刷盘。如果程序在两次写入之间退出，重新打开时，TM 检测到文件末尾恰好多出一个 `ACTIVE` 字节，就会补齐文件头并保留该编号。仅打开 TM 时，已有活动事务仍为 `ACTIVE`，由 `PageCache.open()` 在恢复数据后中止。

## 开发路线

模块划分参考 [MYDB](https://github.com/CN-GuoZiyang/MYDB)。下一步将实现 DataManager，统一选页、扩页、插入和按 UID 读取记录。

| 模块 | 职责 | 进度 |
| --- | --- | --- |
| TM · 事务管理器 | 事务编号、状态持久化与查询 | 已实现 |
| DM · 数据管理器 | 数据页、记录读写、日志与崩溃恢复 | 开发中，已完成数据页、页面缓存、WAL、启动恢复、页面空闲空间索引和数据项 |
| VM · 版本管理器 | 多版本并发控制、事务隔离与锁 | 计划中 |
| IM · 索引管理器 | B+ 树、等值查询与范围查找 | 计划中 |
| TBM · 表管理器 | 表结构、字段和记录操作 | 计划中 |
