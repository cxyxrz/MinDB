# MinDB

MinDB 是一个用 Java 21 从零实现的关系型数据库学习项目。当前已完成事务管理器（TM），可以通过 Java API 分配事务编号、提交或中止事务，并在重新打开文件后查询状态。SQL、表存储和数据回滚属于后续开发计划。

## 运行测试

使用 JDK 21 和 Maven 3.9，在终端执行以下命令。

```bash
git clone https://github.com/cxyxrz/MinDB.git
cd MinDB
mvn clean test
```

也可以在 IntelliJ IDEA 中打开 `pom.xml`，将项目 SDK 设为 21，直接运行 [TransactionManagerTest](src/test/java/com/mindb/backend/tm/TransactionManagerTest.java)。测试使用临时目录，覆盖重启后读取、并发分配编号、提交与中止竞争、文件损坏及创建事务时的写入中断。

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

模块划分参考 [MYDB](https://github.com/CN-GuoZiyang/MYDB)。后续将先实现数据管理器，再接入版本、索引和表管理。

| 模块 | 职责 | 进度 |
| --- | --- | --- |
| TM · 事务管理器 | 事务编号、状态持久化与查询 | 已实现 |
| DM · 数据管理器 | 数据页、缓存、日志与崩溃恢复 | 计划中 |
| VM · 版本管理器 | 多版本并发控制、事务隔离与锁 | 计划中 |
| IM · 索引管理器 | B+ 树、等值查询与范围查找 | 计划中 |
| TBM · 表管理器 | 表结构、字段和记录操作 | 计划中 |
