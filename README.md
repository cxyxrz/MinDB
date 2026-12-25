# MinDB

MinDB 是一个用 Java 21 从零实现的关系型数据库学习项目。目前已实现事务管理器（TM）、引用计数缓存和共享字节数组视图。可以通过 Java API 管理事务，并在重新打开文件后查询状态。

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
    DM --> DATA[("数据页与日志")]

    subgraph Common["通用组件"]
        Cache["AbstractCache<br/>引用计数缓存"]
        Slice["SubArray<br/>字节数组视图"]
    end
    DM --> Cache
    DM --> Slice

    classDef ready fill:#d1fae5,stroke:#047857,color:#064e3b,stroke-width:2px
    classDef planned fill:#f1f5f9,stroke:#64748b,color:#1e293b,stroke-dasharray:5 4
    class TM,XID,Cache,Slice ready
    class SQL,TBM,VM,IM,DM,DATA planned
```

以读取一条记录为例，表管理器将通过索引定位记录，版本管理器根据事务状态判断可见性，数据管理器负责读取记录所在的数据页。下面两个通用组件已完成，可以用于实现这条读取路径。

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

模块划分参考 [MYDB](https://github.com/CN-GuoZiyang/MYDB)。下一步将实现数据页（`Page`）和页面缓存（`PageCache`），再接入日志和崩溃恢复。

| 模块 | 职责 | 进度 |
| --- | --- | --- |
| TM · 事务管理器 | 事务编号、状态持久化与查询 | 已实现 |
| DM · 数据管理器 | 数据页、缓存、日志与崩溃恢复 | 开发中，已完成通用缓存和字节视图 |
| VM · 版本管理器 | 多版本并发控制、事务隔离与锁 | 计划中 |
| IM · 索引管理器 | B+ 树、等值查询与范围查找 | 计划中 |
| TBM · 表管理器 | 表结构、字段和记录操作 | 计划中 |
