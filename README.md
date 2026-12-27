# MinDB

MinDB 是一个用 Java 21 从零实现的关系型数据库学习项目。目前可通过 Java API 持久化事务状态，按 8 KiB 分页读写数据文件，共享缓存中的页面，并把修改先写入预写日志（WAL）。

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
    DM --> PC["PageCache · 页面缓存"]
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
    class TM,XID,Cache,Slice,PC,P,DATA,WAL ready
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

[PageCache](src/main/java/com/mindb/backend/dm/page/PageCache.java) 为 `demo.db` 管理同目录的 `demo.db.log`。首次打开没有日志的旧数据文件时，从现有页面开始记录后续修改。当前格式无法区分旧数据文件与丢失了日志的文件，移动数据库时应一并保留日志和事务文件。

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

示例在退出代码块时正常归还两个页面。[PageWalTest](src/test/java/com/mindb/backend/dm/page/PageWalTest.java) 还验证了另一种情况。独立 JVM 只刷出第一页，提交后直接退出。此时数据文件中的余额是 900 和 1000，日志里能读到两项修改，事务文件确认该事务已提交。自动重做和撤销将在恢复模块实现。

### 文件格式与校验

`.log` 以 8 字节标识 `MINWAL01` 开头。每条记录起始位置就是日志序号（LSN），多字节数值按大端序存储。

| 字段 | 大小 | 用途 |
| --- | --- | --- |
| 正文长度、长度按位取反 | 各 4 字节 | 验证边界并限制读取大小 |
| CRC32C | 4 字节 | 检查正文是否损坏 |
| 类型、XID、页号、页内偏移 | 1 + 8 + 4 + 4 字节 | 定位修改及所属事务 |
| 数据 | 可变 | 新页保存初始化前缀，余下字节补零。更新依次保存等长的旧值和新值 |

[LogRecord](src/main/java/com/mindb/backend/dm/logger/LogRecord.java) 负责记录编解码。`next()` 顺序读取，`rewind()` 将读游标重置到第一条日志。打开日志时会顺序校验，截去末尾未写完的记录。若文件标识、完整记录的长度校验或 CRC32C 不匹配，打开操作会报错并保留原文件。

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

`begin()` 先追加并刷盘一个 `ACTIVE` 字节，再更新文件头并刷盘。如果程序在两次写入之间退出，重新打开时，TM 检测到文件末尾恰好多出一个 `ACTIVE` 字节，就会补齐文件头并保留该编号。已存在的活动事务会保持 `ACTIVE`，供后续恢复模块处理。

## 开发路线

模块划分参考 [MYDB](https://github.com/CN-GuoZiyang/MYDB)。下一步将结合事务状态和 WAL 实现崩溃恢复（Recover）。

| 模块 | 职责 | 进度 |
| --- | --- | --- |
| TM · 事务管理器 | 事务编号、状态持久化与查询 | 已实现 |
| DM · 数据管理器 | 数据页、缓存、日志与崩溃恢复 | 开发中，已完成数据页、页面缓存和 WAL |
| VM · 版本管理器 | 多版本并发控制、事务隔离与锁 | 计划中 |
| IM · 索引管理器 | B+ 树、等值查询与范围查找 | 计划中 |
| TBM · 表管理器 | 表结构、字段和记录操作 | 计划中 |
