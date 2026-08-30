
# 硅藻数据库（DiatomDB）JDK 8 执行计划

> 从简单到复杂、从易到难的渐进式实现路线图。
> 对应 db.md 第 29-35 节的总体设计，落地为一个使用 **JDK 8** 开发的多引擎数据库。

---

## 0. 总览

### 0.1 总体路线图

> **勾选机制**：`[x]` = 已完成；`[ ]` = 未开始/进行中。每个阶段标题下方也有对应状态，随时更新。

- [x] P0 工程基础
- [x] P1 页管理器 + 文件格式          ← 第一步从这里开始（对应 db.md §35 建议）
- [x] P2 B+ 树索引（内存版 → 磁盘版）
- [x] P3 缓冲池 Buffer Pool
- [x] P4 存储引擎接口抽象 + row_mem 引擎     ← 打通 CRUD 全链路
- [x] P5 WAL 预写日志 + 故障恢复             ← 提交集过滤(no-steal)恢复 + CrashTest 崩溃矩阵
- [x] P6 row_disk 引擎整合（B+Tree + BufferPool + WAL）← 聚簇+二级索引 + no-steal 事务恢复
- [x] P7 SQL 解析器（词法 + 递归下降）
- [x] P8 执行器 Executor + 基础优化            ← Volcano 算子管线 + NLJ/HashJoin + 点查优化
- [x] P9 事务与 MVCC + 锁                 ← row_mvcc 内存引擎 + 版本链 + 行锁 + first-committer-wins
- [x] P10 网络层（Netty 4.x + 协议）     ← 每连接 Session 事务绑定 + 小端长度前缀协议 + CLI
- [x] P11 JDBC 驱动（java.sql 标准接口）      ← DBeaver / IDEA / 应用可直连
- [x] P12 Web SQL 工具（REST + 浏览器 UI）  ← Netty HTTP + Jackson + 原生 JS
- [x] P13 数据权限管理（认证 + 授权 + RLS + 脱敏）   ← 已完成（2026-08-20 收尾，auth.bin 持久化 + Shell/Web/JDBC 入口，773 测试全绿）
- [x] P14 字符集与排序规则（Charset + Collation）    ← 完整版
- [x] P15 col_mem 内存列存引擎
- [x] P16 col_disk 磁盘列存引擎（Base + Delta + Compaction）
- [x] P17 优化器 CBO + 跨引擎 JOIN                                ← 已完成（EngineCapability/CostModel/StatManager + Planner/JoinOrder/PlanNode + EXPLAIN + Index NLJ/Hash build 小表/跨引擎，2026-08-18 收尾）
- [x] P18 数据同步 / 分库分表（SHARD BY <col> SHARDS <n>：PK 哈希路由 + 全局扫描）   ← 已完成（shard/ShardedEngine + ShardRouter + ConcatCursor + ExecutorShardTest 8 例全绿）
- [x] P19 集群（Raft 选举/日志复制/快照/故障转移/读写分离）   ← 已完成（cluster/raft 完整状态机 + ClusterNodeServer + Proxy 路由，RaftClusterTest 6 例全绿）
- [x] P20 备份与恢复（全量/增量备份 + binlog + 时间点恢复 PITR/闪回）   ← 已完成（backup/ 全量+增量+Restore+Flashback+Binlog + BACKUP/RESTORE/FLASHBACK/PURGE BINLOG SQL，2026-08-20 核实）
- [x] P21 扩展 SQL 能力（方言 + 视图 + 存储过程 + 触发器 + UDF）        ← 已完成（ViewManager/ProcedureManager/TriggerManager/FunctionRegistry 持久化 + Parser/Executor 端到端，ExecutorViewTest 19 + ProcedureTest 16 + TriggerTest 23 + FunctionRegistryTest 9 + EventTest 11 全绿）
- [x] P22 完整 DDL（DROP/ALTER/TRUNCATE/索引/RENAME）         ← 已完成（用户 2026-08-17 提出，2026-08-18 收尾）
- [x] P23 序列与自增主键（SEQUENCE + AUTO_INCREMENT）            ← 已完成（表隐式序列 + NEXT VALUE FOR + LAST_INSERT_ID，用户 2026-08-17 提出，2026-08-18 收尾）
- [x] P24 混合模式 mix（行式 + 列式同库，mem/disk 变体）            ← 已完成（MixStorageEngine 按表路由 + DbManager 分派 + --db-mode，用户 2026-08-18 提出，2026-08-18 完成）
- [x] P25 内存引擎磁盘持久化（persistence.mode 四模式）            ← 已完成（none/snapshot/aof/both；mix 拒 none 并下发配置，2026-08-18 收尾）
- [x] P25.2 表级懒加载（row_mem/col_mem 启动只读表目录，行数据按表首次访问加载）← 已完成（TableCatalog + per-table 快照/AOF，2026-08-18 收尾）；热冷分离见 P27
- [x] P26 完整约束 + 分区 + 事件调度（UNIQUE/FOREIGN KEY/分区/EVENT）   ← 已完成（ConstraintManager UNIQUE+FK 级联 + PARTITION BY HASH/RANGE + EventScheduler，2026-08-20 核实）
- [x] P27 分层存储（热/冷分离：内存热区 + 磁盘冷区 per-table 树 + 惰性降级）← 已完成（engine/hotcold：HotRegion+ColdRegion+TieredWriteback，row/col 双引擎，2026-08-20 核实）
- [x] P28 多库 + information_schema（多数据库 + **全域信息模式：认证/授权/网络权限/系统配置/库表对象全可查** + 引擎模式约束按库生效）← 已完成（MultiDbEngine 按库路由 + DatabaseCatalog + InfoSchema 28 张虚拟表 + ExecutorMultiDbTest 7 + ExecutorInfoSchemaTest 10 全绿）
- [x] P29 错误码体系（自维护 ErrorCode 常量表 + 英文描述，写入 information_schema 可查 + 网络/JDBC/Web 出口同步）← 已完成（type/errorcode/ErrorCode + ErrorCodeTable/ErrorCodes，SqlHandler/EmbeddedBackend/RemoteBackend/QueryController 出口同步，ErrorCodeTest 12 全绿）
- [x] P30 嵌入式采集同步「快吞慢吐」（edge-sync-design.md 落地：全量迁移 + binlog 增量同步 + 清洗作业）← 已完成（sync/ + etl/ + row_mem binlog + row_disk 批 fsync + durablePosition，969 测试全绿，2026-08-24 收尾）
- [x] P31 SQL99 窗口函数 + 递归查询 + 常用函数扩展（以 MySQL 为基）← 已完成（OVER/PARTITION BY + ROWS/RANGE 帧 + WITH RECURSIVE CTE + UNION [ALL]，WindowOp/RecursiveCteOp，ParserWindowTest 13 + ExecutorWindowTest 20 + ExecutorCteTest 8 全绿）
- [x] P32 Hibernate 方言 + 单 jar 工程（DiatomDialect 让 ORM 直连 + 全模块合一 fat jar）← 用户 2026-08-24 提出，2026-08-24 收尾（jdbc/dialect/DiatomDialect + Resolver + ServiceContributor + diatom-all.jar 单 jar，1032 测试全绿）
- [x] P33 核心引擎 SPI（EngineProvider/EngineCapability + 六大引擎作内置参考实现，用户可自实现 + 时序引擎为后续任务；CREATE TABLE / CREATE DATABASE DDL 可指定引擎）← 用户 2026-08-24 提出，2026-08-24 收尾（engine/spi/EngineProvider + EngineCapability + EngineRegistry 接入 + HashMemProvider 示例引擎）
- [x] P34 时序引擎 tsdb（SPI 第一个外部示例：追加写优化时间序索引 + 保留策略 RETENTION + 降采样 DOWNSAMPLE + AOF 持久化重启恢复）← 用户 2026-08-25 提出（时序引擎单独编号 P34），2026-08-25 收尾（engine/tsdb/TsdbEngine + TsdbProvider + 通用表选项 RETENTION/DOWNSAMPLE 贯穿 Parser/CreateTableStmt/Executor/多库路由，1049 测试全绿）

### 0.2 总体技术栈（JDK 8）

| 模块 | 选型 | 说明 |
|------|------|------|
| 语言 | Java 8（LTS） | 目标发行版本 `--release 8` |
| 构建 | Maven 3.6+ | 统一依赖与模块管理 |
| 测试 | JUnit 4/5 + AssertJ | 每个阶段都配套单元测试 |
| 网络 | Netty 4.1.x | 阶段 P10 引入 |
| 日志 | SLF4J + Log4j2 | WAL 状态、性能观测 |
| 解析器 | 手写（词法 + 递归下降） | 不依赖 Calcite，保留"从零实现"意义 |
| 内存页 | `java.nio` FileChannel / DirectByteBuffer | 零拷贝、避免 GC |
| 并发 | `ReentrantReadWriteLock` + `AtomicLong` + `ConcurrentHashMap` | 数据页锁、事务 ID 生成 |
| 序列化 | 手写字节编解码（`ByteBuffer`） | 禁止 Java 原生 `Serializable` |
| JDBC | `java.sql` 标准接口（内置于 JDK） | 阶段 P11 实现，DBeaver/IDEA/应用可直连 |
| Web | Netty 内嵌 HTTP + 原生 JS + Jackson | 阶段 P12，浏览器执行 SQL |
| 权限管理 | PBKDF2 密码哈希 + `SecureRandom` token + 手写 GRANT/REVOKE | 阶段 P13，完整版（认证/授权/RLS/脱敏） |
| 字符集 | `java.nio.charset.Charset` 注册表 + Collation（binary/_ci/locale） | 阶段 P14，完整版（GBK/UTF-16/ASCII） |
| DDL/序列 | 手写解析扩展 + Catalog 原子重写 + `AtomicLong` 序列分配 | 阶段 P22-P23，DDL 完备化 + SEQUENCE/AUTO_INCREMENT |
| 混合模式 | 引擎注册表按表路由（row/col × mem/disk）+ 启动/建库参数 | 阶段 P24，mix 模式下行列式共存一库 |
| 内存持久化 | row_mem/col_mem 快照 + AOF（复用 P5 WAL 帧格式）+ 表级懒加载（TableCatalog + per-table 快照/AOF） | 阶段 P25/P25.2，Redis 式双模式落盘，mix 必须开启；启动只读表目录 |
| 约束/分区/事件 | 隐式唯一索引 + 外键级联管理器 + 分区路由 + ScheduledExecutorService 调度 | 阶段 P26，UNIQUE/FOREIGN KEY/分区/EVENT（视图/函数在 P21） |
| 分层存储 | 内存热区（TTL/LRU 保鲜）+ 磁盘冷区（per-table VarBTree）+ AOF 增量 | 阶段 P27，热/冷分离：1G/10G 内存表不启动加载，TTL 降级非删除 |

### 0.3 建议目录结构（2026-08-17 已按多模块拆分更新）

```text
diatom-db/                          # 多模块 reactor（父 pom 聚合 3 模块）
├── pom.xml                         # 父 POM
├── db.md                           # 设计文档
├── execution-plan-jdk8.md          # 本文件
│
├── diatom-protocol/                # 协议模块（JDK + slf4j，零引擎依赖；core/jdbc 共用）
│   └── src/main/java/com/github/obhen233/
│       ├── common/                 # 字节工具 ByteUtil（小端 int/long/string 编解码）
│       └── net/
│           ├── protocol/           # QueryPacket / ResultPacket / WireCodec（协议单一事实源）
│           └── client/             # NetClient（阻塞 Socket 客户端，服务端/测试复用）
│
├── diatom-db-core/                 # 核心模块（引擎 + SQL + 网络服务端 + Shell）
│   └── src/main/java/com/github/obhen233/
│       ├── Main.java               # server / client / shell / help 统一入口
│       ├── type/                   # 类型系统（DataType / Schema / Values）
│       │   └── charset/            # 字符集 + 排序规则（P14，规划）
│       ├── storage/                # 存储层
│       │   ├── page/               # 页管理器（P1）
│       │   ├── btree/              # B+ 树（P2：内存版 / 磁盘定长版 / 磁盘变长版）
│       │   ├── buffer/             # 缓冲池（P3）
│       │   ├── wal/                # WAL（P5）
│       │   └── column/             # 列式引擎（P15/P16，规划）
│       ├── engine/row/             # 行式引擎（row_mem P4 / row_disk P6 / row_mvcc P9）
│       ├── sql/                    # 解析器 + AST（P7）
│       ├── exec/operator/          # 执行器算子（P8）
│       ├── txn/                    # 事务 MVCC：TransactionManager / RowVersionStore / LockManager（P9）
│       ├── net/
│       │   ├── protocol/           # FrameCodec（长度前缀拆包粘包）
│       │   ├── handler/            # SqlHandler（每连接会话 + 事务绑定）
│       │   └── client/             # SimpleClient（交互式 CLI）
│       └── shell/                  # 进程内 REPL（不经网络）
│
└── diatom-jdbc/                    # JDBC 驱动（P11，依赖 protocol + core）
    └── src/main/java/com/github/obhen233/jdbc/
        ├── DiatomDriver / DiatomConnection / DiatomStatement
        ├── DiatomPreparedStatement / DiatomResultSet
        ├── DiatomDatabaseMetaData / DiatomResultSetMetaData
        ├── Backend（双后端接口）+ EmbeddedBackend（进程内）/ RemoteBackend（NetClient）
        └── JdbcParams（占位符渲染·防注入）/ JdbcTypes / JdbcResult
```

后续阶段（P12 Web SQL、P13 权限、P19 集群）按需新增模块或并入 `diatom-db-core`。

### 0.4 通用编码规范（贯穿所有阶段）

1. **数据行禁止用 String**：封装 `byte[]` 存字段值，`substring` 在 Java 8 中共享 `char[]` 易致内存泄漏。
2. **禁止 Java 原生序列化**：所有持久化格式手写 `ByteBuffer` 编解码。
3. **对象池优先**：B+ 树节点、查询结果行等高频对象用对象池复用，减少 G1 Full GC。
4. **`--release 8` 编译**：保证只用 Java 8 API，不误用 Java 9+ 特性。
5. **每阶段有验收标准**：完成当前阶段全部验收项后再进入下一阶段。

---

## P0 工程基础 `[x]` 已完成

**目标**：搭好项目骨架、类型系统与通用工具，后续所有阶段建立在之上。

**核心知识点**：Maven 多模块/单模块、日志体系、字节级编解码、单元测试。

**核心类**：

```text
common/
├── ByteUtil.java        # int/long/short 与 byte[] 互转（手写编解码）
├── BufferHelper.java    # ByteBuffer 封装（读写 int/long/变长 byte[]）
├── FileUtil.java        # 文件创建/目录校验/原子 rename
├── Config.java          # 配置加载（Properties）
└── Log.java             # SLF4J 封装
type/
├── DataType.java        # 枚举：INT, BIGINT, VARCHAR, ...
├── Field.java           # 单字段值（按类型编码到 byte[]）
└── Schema.java          # 表结构：列名 + 类型 + 主键标记
```

**JDK 8 注意**：
- 手写编解码时注意 `ByteBuffer` 的字节序（建议 `LITTLE_ENDIAN`），并在 header 记录魔数 + 版本号。
- 不要用 `java.time` 之外的新 API；注意 `--release 8` 下 `List.of` 等不可用，用 `Arrays.asList`。

**验收标准**：
- `mvn clean package` 通过，测试全绿。
- 提供 `ByteUtil` 的 `int`/`long`/`String` 往返测试。
- 单元测试覆盖率主干 > 80%。

**难度**：★☆☆☆☆

---

## P1 页管理器（Page Manager）与文件格式 `[x]` 已完成

**目标**：实现一个能分配、读取、写入固定大小（默认 8KB）磁盘页的模块 —— 数据库的最小 I/O 单元。

**前置**：P0。

**核心知识点**：
- 页的组织：文件头 + 页序列；页号（Page ID）→ 文件偏移 = headerSize + pageId × pageSize。
- 页内布局：页头（魔数、页类型、页内已用空间、校验和）+ 槽位/定长行区域。
- 空闲空间管理：简单用页头 bitmap 或自由页链表（Free List）。
- 追加写 vs 随机写。

**核心类**：

```text
storage/page/
├── Page.java               # 页结构封装（byte[] data + pageId + 修改标记）
├── PageHeader.java         # 魔数、类型、checksum、freeSpace 等元数据
├── PageManager.java        # 基于 FileChannel 读写固定页
│     ├── long pageId = allocate()
│     ├── Page readPage(long pageId)
│     └── void writePage(Page page)     // 采用 FileChannel 随机读写
├── PageChecksum.java       # CRC32 校验
└── DatabaseFile.java       # 数据文件打开/创建/扩展/关闭
```

**JDK 8 注意**：
- 用 `FileChannel` + `ByteBuffer.allocateDirect`（堆外）做随机读写的核心路径，减少 GC。
- 可选做 `MappedByteBuffer` mmap 版本：但 Java 8 下 `MappedByteBuffer` 释放需等 GC，可用 `sun.misc.Unsafe` 手动释放（参考 RocksDB Java 版）。**本阶段先用 FileChannel 版本，mmap 作为 P6 的优化项。**

**验收标准**：
- 能创建 8KB 页、写入随机页并读回内容一致。
- 页写坏时能通过 checksum 检测。
- 单测覆盖：分配、读写、页号边界、文件扩展。

**难度**：★★☆☆☆

---

## P2 B+ 树索引 `[x]` 已完成

**目标**：实现 B+ 树，支持等值查询与范围扫描，时间复杂度 O(log N)。

**前置**：P1（磁盘版依赖页管理器；可先在纯内存对象上验证算法）。

**核心知识点**：
- B+ 树结构：根/内部/叶子节点；叶子存数据（或指针）、内部存分隔键。
- 分裂（Split）与合并（Merge）、下溢（Underflow）处理。
- 顺序访问：叶子节点间用兄弟指针串成链表，支持范围扫描。
- 定位算法：从根节点二分查找下潜到叶子。

**建议路径**（从易到难）：
- [x] 2.1 内存对象版 B+Tree（节点=Java 对象，先跑通算法正确性）
- [x] 2.2 磁盘版 B+Tree（节点落盘到 P1 的 Page）
- [x] 2.3 可变长键/值 + 节点内槽位管理
- [x] 2.4 范围扫描迭代器 Cursor

**核心类**：

```text
storage/btree/
├── BTree.java             # 对外 API：insert / delete / search / rangeScan
├── BTreeNode.java         # 节点（keys[] + values[] / children[]）
├── BTreePageLayout.java   # 节点 ↔ Page 的序列化/反序列化（手写 ByteBuffer 编解码）
├── BTreeSplitter.java     # 节点分裂逻辑
├── BTreeCursor.java       # 范围扫描迭代器（实现 java.util.Iterator）
└── KeyComparator.java     # 键比较器（支持 int/long/String 统一比较）
```

**JDK 8 注意**：
- 节点对象用**对象池**复用，避免频繁分配 GC。
- 用 `ReentrantReadWriteLock` 保护根节点/页内并发（本阶段可先单线程，P9 再做精细锁）。
- 比较器避免装箱：`int` 键直接用 `Integer.compare`，不要 `new Integer`。

**验收标准**：
- 插入 100 万条随机键后，等值查询、范围扫描结果与 `TreeMap` 基准一致。
- 树高保持 O(log N)，节点占用率 > 50%（分裂阈值合理）。
- 删除后树结构正确、不丢数据。

**难度**：★★★★☆

---

## P3 缓冲池（Buffer Pool） `[x]` 已完成

**目标**：将热点数据页缓存在内存，极大减少磁盘 I/O —— 存储引擎的性能核心。

**前置**：P1、P2。

**核心知识点**：
- 固定大小页数组（如 1024 帧）+ 替换策略 LRU / Clock（二次机会）。
- 脏页（Dirty）标记与刷盘（Flush）：`flush` 时机、批量刷盘。
- Pin/Unpin：查询期间锁定帧防止被逐出。
- 页表：pageId → frame 的映射（`HashMap<Integer, Frame>`）。
- 并发：`ReentrantReadWriteLock` 或分段锁保护帧表。

**核心类**：

```text
storage/buffer/
├── Replacer.java           # 替换策略接口：只追踪可逐出帧（pin=0）
├── BufferPool.java         # 对外 API：fetch / pin / unpin / flush / allocate / free
├── BufferFrame.java        # 一帧：帧号 + Page 引用
├── ClockReplacer.java      # Clock（二次机会）替换算法
├── LRUReplacer.java        # LRU 实现（LinkedHashMap accessOrder=true）
└── DiskManager.java        # 包装 PageManager 做真实落盘
```

**JDK 8 注意**：
- 替换器链表用 `java.util.LinkedList` 或手写双向链表 + `HashMap`，避免用 `remove` O(n)。
- 避免 `ConcurrentHashMap` 在极端竞争下的扩容开销；帧表可先用全局 `ReentrantReadWriteLock`。
- 刷盘批量用 `FileChannel` 连续区域，减少系统调用。

**验收标准**：
- 全表扫描 100 万行，Buffer Pool（如 128 帧）命中后耗时显著低于无缓存。
- LRU/Clock 淘汰正确性单测：逐出的是最久未用帧。
- Pin 计数保证查询中页不被逐出。

**难度**：★★★☆☆

---

## P4 存储引擎抽象 + row_mem 引擎 [x] 已完成

**目标**：按 db.md §17 定义 `StorageEngine` 接口，先实现最简单的 **row_mem** 引擎（内存行式），打通 CRUD 全链路。

**前置**：P0、P2。

**核心知识点**：
- 引擎接口设计：`insert / update / delete / get / scan` + `open / close / flush / restore`。
- `EngineRegistry` 工厂注册（SPI / 运行时注册）。
- 内存行式：`ConcurrentHashMap<PK, Row>` 主表 + 二级索引。
- 持久化：AOF（追加日志）+ 定期 Snapshot（参考 Redis）。

**核心类**：

```text
engine/
├── StorageEngine.java       # 接口（与 db.md §17.1 对齐）
├── EngineContext.java       # 引擎上下文（dbPath、config、walManager、scheduler）
├── StorageEngineFactory.java
├── EngineRegistry.java      # 注册中心
engine/row/
├── RowMemoryEngine.java     # row_mem 实现
├── Row.java                 # 行数据（byte[][] 字段，非 String）
├── RowCodec.java            # Row ↔ byte[] 编解码
└── Snapshot.java            # 全量快照 + AOF 重放
```

**JDK 8 注意**：
- `Row` 用 `byte[][]` 存字段，避免大量 String 对象。
- Snapshot 用"临时文件 + 原子 rename"保证一致性（`Files.move(...ATOMIC_MOVE)`）。
- AOF 记录格式用 `RowCodec` 手写编码，不要序列化对象。

**验收标准**：
- 通过 `StorageEngine` 接口完成 INSERT / UPDATE / DELETE / 点查 / 扫描。
- 重启后从 Snapshot + AOF 恢复数据一致。
- 支持按引擎名从 `EngineRegistry` 创建实例。

**难度**：★★★☆☆

---

## P5 WAL 预写日志 + 故障恢复 [x] 已完成

**目标**：实现 Write-Ahead Logging，遵循"先写日志、后写数据"，崩溃后能恢复一致状态。

**前置**：P1、P3、P4。

**核心知识点**：
- WAL 记录类型：BEGIN / INSERT / UPDATE / DELETE / COMMIT / ABORT + LSN（Log Sequence Number）。
- 两阶段写入：先持久化日志（`force` 刷盘），再修改内存/数据页。
- 恢复流程：从日志头开始重放（Redo）已提交事务；用 Undo/补偿记录回滚未提交事务。
- Checkpoint：定期记录刷盘点，缩短恢复时间。
- Group Commit：批量刷盘提升吞吐。

**核心类**：

```text
storage/wal/
├── WalEntry.java            # 日志记录（type + txId + payload + lsn）
├── WalWriter.java           # 追加写日志文件（FileChannel，写后 force）
├── WalReader.java           # 顺序读日志
├── WalManager.java          # 日志生命周期 + LSN 分配（AtomicLong）
├── Recovery.java            # 重启恢复：Redo 已提交 / 回滚未提交
└── Checkpoint.java          # 检查点元数据（记录刷到哪个 LSN/页）
```

**JDK 8 注意**：
- 用 `FileChannel.force(true)` 保证日志落盘；可先用简单模式（每事务一次 force）。
- 日志文件预分配大小 + 记录头定长，恢复时能跳过损坏的尾部记录（torn write）。
- 不要把 WAL 记录对象池做得过复杂；先保证正确性，再优化吞吐。

**验收标准**：
- 模拟崩溃（写入中途 `kill`/异常）：重启后已提交事务数据不丢，未提交事务被回滚。
- 事务提交前日志必须先落盘（可通过"先 force 日志、后写数据页"断言验证）。
- 提供 `CrashTest`：随机在写入点中断并校验恢复结果。

**难度**：★★★★★

---

## P6 row_disk 引擎整合 [x] 已完成

**目标**：把 B+ 树（P2）+ Buffer Pool（P3）+ WAL（P5）整合为 **row_disk** 引擎（磁盘行式，对标 InnoDB），支持事务性 CRUD。

**实现要点**（row_disk，216 tests green）：
- **存储布局**：`catalog.bin`（表定义目录，DDL 即原子重写）+ `wal.log`（共享 WAL）+ `<table>.tree`（聚簇索引，叶子存整行）+ `<table>.<index>.idx`（二级索引，叶子存主键）。
- **写入路径（WAL-first）**：自动提交 = append + force → 写树；事务 = deferred-write（变更先入内存 overlay，commit 先 force COMMIT 再写树，**no-steal 天然成立**）。
- **崩溃恢复**：catalog → 全量幂等重放 WAL → **重建全部二级索引**（从聚簇树回填），任意崩溃点收敛到一致状态。
- **事务（单活动事务）**：BEGIN/COMMIT/ABORT + undo 前像，回滚 = 排除即回滚；事务内读合并 overlay（read-your-writes）。
- **二级索引**：非唯一列用复合键 `[len][列值][len][主键]` 不互相覆盖；等值点查 + 回表；NULL 不入索引。

**前置**：P2、P3、P5、P4。

**核心知识点**：
- B+ 树聚簇索引：叶子节点存完整行（主键即聚簇索引）。
- 写入路径：`INSERT → WAL(顺序I/O) → Buffer Pool(脏页) → 异步刷数据页(随机I/O)`。
- 读路径：`查 B+Tree → 加载页到 Buffer Pool → 返回行`。
- 二级索引（可选）：非聚簇索引叶子存主键值，需回表。
- mmap 优化：可选把数据文件 `FileChannel.map` 映射，减少复制。

**核心类**：

```text
engine/row/
├── RowDiskEngine.java       # row_disk 实现（组合 BTree + BufferPool + WAL）
├── RowBTreeIndex.java       # 基于 B+ 树的聚簇索引
├── SecondaryIndex.java      # 二级索引（可选）
├── MmapDataFile.java        # mmap 版本数据文件（优化项）
└── DoubleWriteBuffer.java   # 可选：防页撕裂
```

**JDK 8 注意**：
- 节点锁用 `ReentrantReadWriteLock`：页级读写锁，粒度到页而非全局。
- mmap 释放问题：Java 8 `MappedByteBuffer` 需 GC 回收，若使用 `sun.misc.Unsafe` 手动释放，务必谨慎并加保护（版本隔离）。
- 脏页刷盘用后台 `ScheduledExecutorService`（如每 100ms），避免阻塞事务路径。

**验收标准**：
- 与 row_mem 一致的 CRUD 语义，但数据持久化在磁盘。 ✅ RowDiskEngineTest.testBasicCrud 等 19 例
- 崩溃恢复后（配合 P5）数据一致。 ✅ RowDiskCrashTest：树文件丢失后 WAL 全量重建、未提交/中止事务回滚、torn 残尾容忍
- 二级索引（非唯一列）点查 + 回表 + DML 维护 + 恢复重建。 ✅ SecondaryIndexTest 7 例 + 引擎集成
- 大数据量（100 万行）下点查、范围扫描性能可用。 ⏳ 正确性先行，性能验收留待 P8 执行器阶段

**难度**：★★★★★

---

## P7 SQL 解析器 [x] 已完成

**目标**：手写词法分析 + 递归下降解析器，把 SQL 文本解析成 AST。

**实现要点**（P7，265 tests green）：
- **词法（Lexer）**：全 `char[]` 手工扫描无正则；关键字用「枚举前段 + 大写查表」识别（保留字可用反引号 `` `order` `` 转义为标识符）；数字手写扫描（整数/小数/指数 `.5`、`2e3`）；字符串 `''` 转义；注释 `--` 行 + `/* */` 块；行列号随扫描更新供错误定位。
- **语法（Parser）**：递归下降；SELECT（DISTINCT/投影/别名/WHERE/ORDER BY ASC|DESC/分页）、INSERT（列清单 + 多行 VALUES）、UPDATE（SET 多赋值 + WHERE）、DELETE、CREATE TABLE（六种类型 + VARCHAR(n) + NOT NULL + 列级/表级 PRIMARY KEY）。分页用 `PAGE n SIZE m`（n 0 起始，PAGE 必须搭配 SIZE；只写 `SIZE m` 时 page 默认 0；`PAGE -N` = 倒数第 N 页，从后向前分页），不保留 LIMIT。
- **表达式优先级**：OR > AND > NOT > 比较(单比较不链接) > 加减 > 乘除 > 一元(+ -) > 主元（字面量/列引用/限定列/`t.*`/函数调用/括号）。
- **AST**：`AstNode`（紧凑 `toString` + 缩进 `toStringTree`）+ 语句/表达式节点；WHERE 直接为 `Expression` 字段（未单独建 WhereClause 类）。
- **错误处理**：词法/语法错误统一抛 `SqlParseException`，携带 1 起始行/列号。

**前置**：P0、P4（引擎已可用）。

**核心知识点**：
- 词法：Token 类型（关键字、标识符、数字、字符串、运算符、括号、逗号）。
- 语法：SQL 的 BNF → 递归下降实现，支持 `SELECT` / `INSERT` / `UPDATE` / `DELETE` / `CREATE TABLE`。
- 表达式：二元运算、比较、逻辑（AND/OR/NOT）、字面量、列引用、`WHERE` 条件。
- 错误处理：词法/语法错误的定位与提示。

**核心类**：

```text
sql/
├── ast/
│   ├── AstNode.java          # 基类（紧凑 toString + 缩进 toStringTree）
│   ├── Statement.java        # 语句标记基类
│   ├── SelectStmt.java / InsertStmt.java / UpdateStmt.java / DeleteStmt.java
│   ├── CreateTableStmt.java  # 含嵌套 ColumnDef
│   ├── Expression.java       # 表达式标记基类
│   ├── LiteralExpr.java / ColumnRefExpr.java / BinaryExpr.java / UnaryExpr.java
│   ├── FuncCallExpr.java / StarExpr.java
sql/
├── Token.java                # 词法单元（type + text + line + col）
├── TokenType.java            # 关键字/字面量/标点枚举（关键字段序 + 大写查表）
├── Lexer.java                # 词法分析器
├── Parser.java               # 递归下降语法分析器
└── SqlParseException.java    # 带行列号的解析异常
```

**JDK 8 注意**：
- 解析器全部用 `StringBuilder`/`char[]` 手工扫描，避免正则（性能差且难调试）。
- 标识符与关键字用 `Map<String, TokenType>` 常量表。
- 数字解析手写（避免 `Double.parseDouble` 的隐式精度问题）。
- ⚠️ javadoc 中勿写字面 `*/` 序列（如 `t.*/函数`），会提前闭合块注释导致编译失败。

**验收标准**：
- 解析 `SELECT id, name FROM t WHERE id = 1 AND age > 18` 生成正确 AST。 ✅ ParserTest.testSelectBasic
- 支持 `INSERT INTO t (id,name) VALUES (1,'a')` 等五类语句。 ✅ ParserTest（INSERT/UPDATE/DELETE/CREATE TABLE）
- 非法 SQL 抛出带行列号的明确错误。 ✅ ParserTest 8 例错误定位（行列号精确）
- 提供 AST 的 `toString`/`toStringTree` 便于调试。 ✅ ParserTest.testToStringAndTree
- 词法：关键字/标识符（反引号）/数字（整数/小数/指数）/字符串（'' 转义）/双字符运算符/注释/行列号。 ✅ LexerTest 17 例

**难度**：★★★☆☆

---

## P8 执行器 Executor

**目标**：实现执行计划与执行器，把 AST 翻译成可执行的算子流水线，调用存储引擎接口返回结果。

**前置**：P7、P4。

**核心知识点**：
- 执行计划节点：`SeqScan` / `IndexScan` / `Filter` / `Projection` / `Insert` / `Delete` / `Update`。
- Volcano 模型（一次一行 Pull）或迭代器模型（`Iterator<Tuple>` 流水线）。
- 表达式求值：在 Tuple 上计算表达式。
- 简单 Join（策略选择已由 P17 优化器完成）：
  - Nested Loop Join（小表驱动大表 + 索引点查 = Index Nested Loop）。
  - Hash Join（build 小表 → probe 大表）。
- 结果集组织与类型投影。

**核心类**（已实现，P8 落地版；计划层与算子层合并，无独立 plan/ 包）：

```text
exec/
├── Executor.java             # 顶层入口：AST → 算子管线 → QueryResult（P8）
├── Tuple.java                # 输出行（列值数组 + 来源 Row + TupleSchema）
├── TupleSchema.java          # 列元数据（table/column/type）+ 限定/未限定列解析
├── Values.java               # 规范化值：解码/编码、跨类型比较、算术、SQL 三值逻辑、哈希
├── ExprEvaluator.java        # 表达式在 Tuple 上求值（字面量/列/一元/二元/函数）
├── Functions.java            # 标量函数库：LENGTH/UPPER/LOWER/ABS/ROUND/CONCAT/COALESCE
├── Projection.java           # 投影项：表达式 + 输出名 + 类型名
├── QueryResult.java          # 结果集：列名/类型/行 + 影响行数 + 对齐文本渲染
├── SqlExecException.java     # 执行期异常
└── operator/
    ├── Operator.java         # 算子接口：open / next / close / schema
    ├── ScanOp.java           # 顺序全表扫描 或 主键点查（IndexScan）
    ├── FilterOp.java         # WHERE 谓词过滤（三值逻辑，仅 TRUE 保留）
    ├── ProjectOp.java        # 投影：逐行求值 SELECT 项
    ├── OrderByOp.java        # 物化排序（含 ORDER BY 别名回退）
    ├── NestedLoopJoinOp.java # 嵌套循环连接（ON 任意谓词；null=交叉连接）
    ├── HashJoinOp.java       # 等值 Hash Join（build 右表 → probe 左表）
    └── AggregateOp.java      # 无 GROUP BY 全表聚合（COUNT/SUM/AVG/MIN/MAX）
```

**JDK 8 注意**：
- 算子生命周期用 `open/next/close` 显式管理，close 里释放资源（pin 页、关闭游标）。
- `HashJoinOp` 的 hash 表用 `HashMap<Object, List<Tuple>>`，键尽量用原生包装的最小类型，减少装箱。
- 结果集逐行返回（Pull），不要一次性 `List` 全量物化（除非 `LIMIT` 场景）。

**实现要点（2026-08-17）**：
- **Parser 增补 JOIN**：`TokenType` 关键字段段新增 `JOIN/INNER/ON`（须排在 `VARBINARY` 前）；`SelectStmt` 由单表改为 `List<TableSource> tables` + `List<Join> joins`（`TableSource/Join` 内嵌类），保留单表 `table()` 兼容旧测试；`parseAlias()` 支持 `AS alias | 裸 alias`。`BinaryExpr.toString()` 改用 `op.symbol()`（`EQ→=`）渲染。
- **StorageEngine.schema(String)**：新增 `default` 方法返回表结构（`row_mem`/`row_disk` 各自覆写），执行器据此解析列引用与构建行。
- **规范化值类型**：INT/BIGINT→`Long`，FLOAT/DOUBLE→`Double`，VARCHAR→`String`，VARBINARY→`byte[]`，布尔字面量→`Boolean`，NULL→`null`。比较/算术先统一为 Long/Double。
- **点查优化（IndexScan）**：`detectPointKey` 探测 `WHERE pk = 常量`（pk 为表主键、常量为字面量），编码成主键字节走 `engine.get`；其余谓词仍走 FilterOp 过滤。
- **Join 选择**：逗号连接/无 ON JOIN → NLJ 交叉连接；`col = col` 等值 ON → `HashJoinOp.tryCreate`（HashKey 数值规范化保证 `1` 与 `1.0` 同键，probe 后再过一遍 ON 保正确），否则回退 NLJ。
- **DML 复用来源行**：UPDATE/DELETE 经 Scan+Filter 取 Tuple，Tuple 携带来源 `Row`，未赋值列保留原字节、主键变更走 delete+insert；engine I/O 的 IOException 包成 `SqlExecException`。
- **聚合**：无 GROUP BY 全表聚合输出单行；非聚合列引用抛「must appear in an aggregate function」；`SUM` 遇浮点提升 Double、纯整型和保持 Long。
- **⚠️ 踩坑：Java 三元表达式类型提升**——`hasDouble ? sumD + sumL : sumL` 两侧为 double/long，整体提升为 double，导致整数 SUM 也被宽化成 `115.0`。须拆成 if/else 显式返回（AggregateOp.SumAcc）。
- **分页复用**：`PAGE n SIZE m`（n≥0 正向、`PAGE -N` 倒数第 N 页）在结果集后处理 `paginate()` 实现；`PAGE 0 SIZE 2` 取前 2 行。

**验收标准**：
- `SELECT * FROM t` 全表扫描正确。
- `SELECT id, name FROM t WHERE id = 1` 走 IndexScan（若有索引）结果正确。
- `INSERT` 插入后立即可见，`UPDATE/DELETE` 生效。
- 两表 Join（Nested Loop 与 Hash Join 各一版）结果与预期一致。
- **测试**：`ExecutorTest` 38 例对 row_mem + row_disk 双引擎跑同一套 SQL 用例（CRUD、WHERE 三值逻辑、投影算术、ORDER BY/DISTINCT/分页/负数页码、聚合、标量函数、交叉/等值/非等值 Join、点查、UPDATE 主键变更、DELETE、NOT NULL/主键/值数校验、close 重开持久化）+ ParserTest 增补 7 例 JOIN 解析。全量 **320 个测试全绿**（P8 新增 45：ExecutorTest 38 + ParserTest JOIN 7）。

**难度**：★★★★☆

---

## P9 事务与 MVCC

**目标**：引入事务、多版本并发控制（MVCC）与锁，实现"读不阻塞写、写不阻塞读"，保证 ACID。

**前置**：P5、P6、P8。

**核心知识点**：
- 事务对象与事务 ID：`AtomicLong` 生成单调递增 txnId（对应 db.md §34 技术栈）。
- 版本模型：每行记录带 `version` / `begin_txn` / `end_txn`（或维护行版本链）。
- MVCC 可见性：读只看到 `version <= 当前快照版本` 且未回滚的行。
- 隔离级别：Read Committed / Repeatable Read（快照隔离）。
- 行锁 + 写意向：`ReentrantReadWriteLock` 保护页/行，写锁串行化写。
- Commit / Rollback：结合 WAL（P5）做提交与回滚。

**核心类**：

```text
txn/
├── Transaction.java          # txnId + 状态（active/committed/aborted）+ 快照版本
├── TransactionManager.java   # begin / commit / abort + txnId 分配（AtomicLong）
├── TransactionContext.java   # 线程绑定当前事务（ThreadLocal）
├── Version.java              # 行版本元数据（begin_txn / end_txn / deleted）
├── RowVersionStore.java      # 版本存储（可复用 row_mem/row_disk 的 Row + version）
├── LockManager.java          # 行/页锁（ReentrantReadWriteLock 封装）
└── IsolationLevel.java       # READ_COMMITTED / REPEATABLE_READ
```

**JDK 8 注意**：
- `ThreadLocal<TransactionContext>` 绑定事务上下文，注意线程池下清理（`remove()`）防泄漏。
- `AtomicLong` 用 `getAndIncrement()` 分配 txnId。
- MVCC 可见性判断函数用 `volatile`/`final` 字段，避免额外锁。
- 锁粒度先做页级（简单），再优化到行级。

**验收标准**：
- 两个事务并发写不互相覆盖（脏写被防止）。
- 读事务在并发写期间读到一致快照（Snapshot Isolation）。
- 回滚后数据恢复原状，已提交事务数据持久。
- 模拟并发读 + 并发写 1 万条，无死锁且结果正确（死锁检测或超时）。

**实现要点（2026-08-17）**：
- **范围决策**：新增**内存 MVCC 引擎 `row_mvcc`**（`engine/row/RowMvccEngine`），不复用 WAL 落盘——崩溃持久化属 P5/P6 `row_disk` 领域；P9 聚焦并发/隔离，"已提交数据持久"= 提交后引擎内持续可见、回滚不撤销，由内存引擎满足。验收 1 万条并发读+写由 `RowMvccEngineTest` 多线程断言。
- **版本模型**：`RowVersionStore` 每主键一条 `ConcurrentLinkedDeque<Version>` 版本链，**新版本在链头**；`Version{ creatorTxn; Row row }`（`row==null`=墓碑）。可见性 `visibleRow(pk, myTxn, snapshot, tm::commitOf)`：`creator==myTxn`（read-your-writes）或 `commitOfTxn[creator] <= snapshot`（链头→尾取第一个可见）。`committedRows` 维护提交后快照（供重复键校验/rowCount/键枚举）。
- **快照隔离**：`Transaction.snapshot` 在 `begin` 时取 `tm.watermark()`（RR 固定）；RC 于每条语句写前 `refreshSnapshot(watermark)` 刷新。`tm.commitOf(txnId)` 从 `ConcurrentHashMap<Long,Long> commitOfTxn` 读取，abort 无记录 ⇒ 未提交/中止版本永不可见。
- **写路径（防脏写 + 死锁规避）**：`LockManager` 以 `table+'\u0000'+Arrays.toString(pkBytes)` 为键映射 `ReentrantLock`，`tryLock(timeoutMs)` 超时抛 `LockTimeoutException`；写锁持有到 commit/rollback。事务外 DML 自动包隐式事务（begin→op→commit）；`acquireLock` 按 `t.locks()` 集合判重避免重入计数错乱。
- **first-committer-wins 冲突检测（commit 时）**：`conflictingCommit(pk, myTxn, snapshot, commitOf)` 扫链，存在 `creator != me && commitOf[creator] > mySnapshot` 的已提交版本 ⇒ `CommitConflictException`（覆盖 lost-update）；随后 `commitApplied` 把本事务最新行/墓碑刷入 `committedRows`。`TransactionContext.commit` 用 `finally { releaseAll; current.remove() }` 防 JDK8 线程池 ThreadLocal 泄漏。
- **引擎无 synchronized**：并发写靠 per-row 行锁串行化；读走版本链快照，`scan` 物化可见行列表 → `ListCursor`。`begin/commit/rollback` 实现 `TransactionalEngine`；`flush/checkpoint/restore/applyWal` 为 no-op；`currentVersion()` 返回 `tm.watermark()`。配置 `isolation.level`（默认 `REPEATABLE_READ`）+ `lock.timeout.ms`（默认 1000）。
- **SQL 端到端**：`TokenType` 关键字段段插入 `BEGIN/COMMIT/ROLLBACK`（保持 `ordinal() <= VARBINARY.ordinal()` 连续）；`TransactionStmt`（`enum Action`）+ `Parser.parseTransactionStmt`；`Executor.executeTransaction` 对非 `TransactionalEngine` 抛 `SqlExecException`，`IOException/IllegalStateException/CommitConflictException` 包成 `SqlExecException`。
- **⚠️ 踩坑**：① 多捕获 `catch (RuntimeException | IOException e)` 重抛时 LUB 为 `Exception`，方法只声明 `throws IOException` ⇒ 编译失败，须拆成两个独立 catch；且 `WriteOp.run` 必须 `throws IOException`。② 表名规范化：DML 记录 `WrittenKey` 须用 `normalize(schema.tableName())`，否则 `commitEffect` 查 `tables.get(wk.table)` 键不匹配。③ `SELECT COUNT(*)` 返回 `Long`，测试断言须写 `2L` 而非 `2`（Integer 不匹配）。
- **验收**：`RowMvccEngineTest` 19（CRUD/重复键/RR 快照/RC 语句级刷新/read-your-writes/回滚/冲突/锁超时/1 万并发同异键）+ `ExecutorTransactionTest` 8（BEGIN·INSERT·COMMIT / ROLLBACK / 跨事务持久 / 无事务 COMMIT 报错 / row_mem 事务报错 / 默认 RR）+ `RowVersionStoreTest` 7 + `TransactionManagerTest` 6 + `LockManagerTest` 6 + ParserTest 增补 2。**全量 368 个测试全绿**（既有 320 + 新增 48）。

**难度**：★★★★★

---

## P10 网络层（Netty）

**目标**：用 Netty 4.x 实现服务端，接收客户端 SQL 并返回结果，支持高并发连接。

**前置**：P8、P9。

**核心知识点**：
- Netty 核心：`ServerBootstrap`、`EventLoopGroup`、`ChannelPipeline`、编解码器。
- 协议：自定义二进制协议或文本协议（JSON / 简单行协议）。
- 编解码器：`ByteToMessageDecoder` / `MessageToByteEncoder` 拆包粘包。
- 每连接会话状态 + 事务绑定（P9 的 TransactionContext 绑定到 channel）。
- 背压与线程模型：IO 线程不做重活，业务放 worker 池。

**核心类**：

```text
net/
├── DatabaseServer.java       # 启动 Netty，监听端口
├── protocol/
│   ├── ProtocolCodec.java    # 编解码器（拆包粘包处理）
│   ├── QueryPacket.java      # 请求包（SQL 文本 / sessionId）
│   └── ResultPacket.java     # 响应包（行集 / 元数据 / 错误）
├── handler/
│   ├── SqlHandler.java       # 收到 SQL → Parser → Executor → 返回结果
│   └── SessionHandler.java   # 会话管理（事务绑定）
└── client/
    └── SimpleClient.java     # 测试用命令行客户端
```

**JDK 8 注意**：
- Java 8 **没有虚拟线程**，不要为每连接建 Thread；依赖 Netty 的 NIO EventLoop。
- 业务执行（解析+执行）放独立 worker 线程池，IO 线程只负责收发，避免阻塞 EventLoop。
- 响应对象复用 `ByteBuf`，用 `ByteBufAllocator` 分配，避免 GC。

**验收标准**：
- 单机 1000 并发连接，SQL 查询与写入均正确返回。
- 拆包粘包（大 SQL / 批量请求）处理正确。
- 事务会话：同一连接内 `BEGIN/COMMIT/ROLLBACK` 隔离正确。
- 提供一个可交互的 CLI 客户端。

**实现要点（2026-08-17，全量 395 测试绿）**：
- **包结构**：`com.github.obhen233.net`（`DatabaseServer` 启动/`Session` 会话）+ `net.protocol`（`QueryPacket`/`ResultPacket`/`WireCodec`/`FrameCodec`）+ `net.handler`（`SqlHandler`）+ `net.client`（`NetClient`/`SimpleClient`）。
- **依赖**：离线仓无 `netty-all` 的 alimaven 标记（Maven `_remote.repositories` 只记 nexus/public），`-o` 解析失败 → 改引**六个具体模块** netty-buffer/codec/common/handler/resolver/transport 4.1.101.Final（均已带 alimaven 标记），离线解析正常。
- **协议 = 小端 + 长度前缀帧**（对齐 ByteUtil 小端惯例）：`[int len LE][payload]`，len=payload 长度（不含 4B 前缀）。入站 `LengthFieldBasedFrameDecoder(LITTLE_ENDIAN, 64MB, 0, 4, 0, 4, true)` 拆包粘包（剥离前缀后纯 payload 给下游）；出站 `MessageToByteEncoder<byte[]>` 加前缀。查询 payload `[int sqlLen][UTF-8 sql]`；结果 payload `[byte kind]` kind=0 OK `[long affected][int msgLen][msg]` / 1 QUERY `[int colCount][列名+类型][int rowCount][行值]` / 2 ERROR `[int line][int col][msg]`。值 tag：0 NULL/1 LONG 8B/2 DOUBLE 8B/3 STRING/4 BYTES/5 BOOLEAN（`WireCodec` 单一事实源，服务端/客户端/测试共用）。
- **会话事务绑定 = 每连接一个 `TransactionContext`**：`RowMvccEngine` 加 `ThreadLocal<TransactionContext> activeCtx`（当前线程生效）+ `activeContext()`（回退默认 `ctx`）+ `newTransactionContext()`（共享 tm/locks/commitEffect）+ `runInSession(ctx, Callable)`（save/set/restore）。引擎内全部 `ctx.xxx`（11 处）改 `activeContext().xxx`，引擎直用（无会话）语义不变。`Session` 持自有上下文，`execute` 经 `runInSession` 包裹 → 同一连接 BEGIN/DML/COMMIT 全程绑定自己的上下文对象，跨连接（即使共享 EventLoop 线程）隔离正确。
- **线程模型 = 在 EventLoop 线程内联执行 SQL**（非 worker 池）：P9 事务依赖「同一事务同一线程」，Netty 保证同连接 channelRead 串行、始终同一线程 → 线程亲和天然满足，且避免每连接建 Thread。内存引擎查询快，EventLoop 短暂阻塞可接受。worker 池为后续优化（届时需按 session 钉线程）。
- **生命周期**：`DatabaseServer`（`ServerBootstrap` boss=1 + `NioEventLoopGroup()`，`SO_BACKLOG=128`/`TCP_NODELAY`，`port=0` 取临时端口，close 时 channel.close + shutdownGracefully 同步等待端口释放）；`SqlHandler` channelActive 建 Session / channelRead 解码→执行→编码写出 / channelInactive 关会话（未提交事务回滚）/ exceptionCaught 发 ERROR 包后关连接。
- **客户端**：`NetClient`（阻塞 Socket，写 `[int len LE][encodeQuery]`，读 4B LE len + payload → decodeResult）；`SimpleClient`（stdin 逐行 SQL，QUERY 用 `QueryResult.format()` 渲染表格）。
- **测试**：`NetworkProtocolTest` 12（WireCodec 往返含 ~1MB 大 payload + EmbeddedChannel 分片喂入帧解码，半帧不提前出）；`NetworkServerTest` 11（端到端 CRUD/DML affectedRows/坏 SQL 行列号/缺表/~100KB 往返/会话 ROLLBACK+COMMIT/无 BEGIN 报错/跨连接隔离/20 并发连接）；`NetworkConcurrencyTest` 4（50 client×20 行=1000、8 线程同键竞争无死锁、跨轮事务保持、close 后端口可复用）。
- **⚠️ 踩坑**：`SELECT 1` 无 FROM 是解析错误（Parser 强制 `expectKeyword(FROM)`），测试往返用真实 DDL/DML；`COUNT(*)` 返回 `Long`，断言写 `1L` 非 `1`（JUnit assertEquals(Integer, Long) 失败）。
- **统一入口（收尾，399 tests green）**：`Main` 按首参数分派 `server`/`client`/`shell`/`help`；maven-shade 打 `target/diatom-db.jar`（`Main-Class` + Services + Log4j2Plugins.dat append + 剔签名）；`System.out/err` 强制 UTF-8（`FileDescriptor.out`）修 Windows GBK 乱码。`Shell` = 进程内 REPL（不经网络，`--db/--engine` 默认 row_mvcc），`execute(String)` 可测，事务提示符 `diatomdb(tx)> `，`exit/quit` 走 `isExitCommand` 在 REPL 循环拦截。

**难度**：★★★★☆

---

## P11 JDBC 驱动（java.sql）

**目标**：实现 `java.sql.Driver / Connection / Statement / PreparedStatement / ResultSet` 标准接口，让数据库能被 JDBC 客户端（DBeaver、IntelliJ、Java 应用）直连。

**前置**：P8（执行器）、P9（事务）、P10（网络层，远程模式）。

**核心知识点**：
- JDBC 体系：`DriverManager` 注册、URL 解析（`jdbc:diatom://host:port/db`）、Connection/Statement/PreparedStatement/ResultSet 生命周期。
- 两种接入模式：
  - 嵌入式（Embedded，进程内）：驱动直接调用 Executor，不经过网络。
  - 远程（Remote）：驱动内部作为 Netty 客户端连 P10 服务端，走自定义二进制协议。
- PreparedStatement 参数绑定：`?` 占位符 → 参数化查询（同时防 SQL 注入）。
- 事务接口映射：`setAutoCommit / commit / rollback / setTransactionIsolation` 映射到 P9 的 TransactionManager。
- 元数据：`DatabaseMetaData`（库表）、`ResultSetMetaData`（列名/类型）。

**核心类**：

```text
jdbc/
├── DiatomDriver.java          # implements java.sql.Driver（static 注册到 DriverManager）
├── DiatomConnection.java      # 事务绑定 + 执行入口（嵌入式/远程两种模式）
├── DiatomStatement.java       # executeQuery / executeUpdate / execute
├── DiatomPreparedStatement.java
├── DiatomResultSet.java       # 行集迭代（包装 Executor 输出的 Tuple）
├── DiatomDatabaseMetaData.java
└── DiatomResultSetMetaData.java
```

**JDK 8 注意**：
- `java.sql` 是 Java 8 内置标准 API，直接实现接口即可，无需额外依赖。
- 防 SQL 注入：PreparedStatement 参数按类型编码后交给执行器，**不要拼接字符串**。
- `DriverManager.registerDriver` 放在 static 块，URL 前缀 `jdbc:diatom:`。
- ResultSet 逐行 `next()` 按需拉取，避免大结果集一次性物化。

**验收标准**：
- 嵌入式模式通过 JDBC 完成 CRUD + 事务（commit/rollback）与 `SELECT` 结果正确。
- 远程模式连上 Netty 服务端，行为与嵌入式一致。
- 用 DBeaver / IDEA Database 面板能连上并执行 SQL。
- PreparedStatement 参数化查询正确、能防注入。

**实现要点（2026-08-17，全量 430 测试绿）**：
- **模块拆分（JDBC 独立成 module）**：`diatom-jdbc` 依赖 `diatom-protocol`（JDK+slf4j）+ `diatom-db-core`（引擎/执行器/Netty）；`java.sql` 为 JDK 内置无需额外依赖。`META-INF/services/java.sql.Driver` 注册 `DiatomDriver`。
- **双后端架构 + 薄驱动懒加载**：`Backend` 接口 + `JdbcResult` **只依赖 JDK+protocol（零 core 依赖）**；`EmbeddedBackend`（`EngineRegistry.create` + `Executor`，row_mvcc 用 `newTransactionContext` + `runInSession`）与 `RemoteBackend`（`NetClient`）各自实现。Java 类懒加载保证**远程 URL 路径永不自举嵌入式后端**——远程部署只需薄 jar + protocol + core。URL：`jdbc:diatom://host[:port]`（或 `remote://` 前缀）→ 远程；`jdbc:diatom:/path` / `embedded:/path` → 嵌入式。默认端口 **9609**。
- **事务编排在 `DiatomConnection`**：autoCommit=false 时首条非事务语句前懒发 `BEGIN`（`isTransactionStatement` 识别 BEGIN/COMMIT/ROLLBACK/START 前缀），commit/rollback 发 `COMMIT`/`ROLLBACK`，`setAutoCommit(true)` 隐式提交未决事务。远程以 SQL 驱动服务端会话事务（P9/P10 每连接 TransactionContext）；嵌入式直接 `runInSession`（复用 mvcc 会话上下文）。隔离级别嵌入式映射 2→READ_COMMITTED / 4→REPEATABLE_READ（经 `mvcc.setIsolation`），远程不可改（服务端固定 RR）。
- **PreparedStatement 注入防护**：`JdbcParams.render` 单趟状态机（CODE/STRING/QUOTED_IDENT/LINE_COMMENT/BLOCK_COMMENT，尊重 `''` 转义、反引号标识符、注释）把 `?` 替换为按类型渲染的字面量（String `'`→`''`、Boolean TRUE/FALSE、Number `toString`/`toPlainString`、null→NULL）；参数多/少即报错。**字符串/注释内的 `?` 不会被当占位符**。`setBytes` 抛 `SQLFeatureNotSupportedException`（解析器无十六进制字面量）。
- **元数据**：`DiatomDatabaseMetaData`（~160 方法）getTables（10 列 + LIKE 模式过滤 + TABLE 类型）/ getColumns（24 列，嵌入式取 `engine.schema`，远程暂空）/ getPrimaryKeys / getTypeInfo(7 行) / getTableTypes / 能力布尔；`DiatomResultSetMetaData` 包装 `JdbcResult`。**LIKE→regex 用 `Pattern.compile(regex, CASE_INSENSITIVE)`，不能先 toLowerCase 再 matches（会把 `\Q...\E` 变 `\q...\e` → PatternSyntaxException）**。
- **ResultSet**：`TYPE_SCROLL_INSENSITIVE` + `CONCUR_READ_ONLY`，支持 next/previous/absolute/relative/first/last/beforeFirst/afterLast；数值转换 `Number` 通吃（元数据列 Integer 值也能 getInt）。**当前 ResultSet 关闭后 `getUpdateCount()` 返回 -1**（对齐 MySQL）。
- **LIST_TABLES 协议**（空帧=表清单）：`SqlHandler.channelRead` 对 len=0 payload 调 `session.listTables()`；`NetClient.listTables()` 发空帧收 QUERY `[TABLE_NAME]`。`DatabaseMetaData.getTables` 双后端统一。
- **测试**：`EmbeddedJdbcTest` 21（驱动注册/URL/CRUD/值类型/Null/空结果/execute/预处理基础+注入防护+参数不足/setBytes 不支持/事务回滚+提交+autoCommit 切换/隔离级别/元数据三件套/ResultSetMetaData/滚动/批处理/错误处理/关闭态）+ `RemoteJdbcTest` 9（同套语义过网络：CRUD/注入防护/事务回滚+提交/表清单元数据/错误传播/隔离不可改/关闭态）＝ 30 全绿。
- **⚠️ 踩坑**：① 解析器列类型只有 INT/BIGINT/FLOAT/DOUBLE/VARCHAR/VARBINARY（无 BOOLEAN 列）→ 布尔列测试用 `INT` 存 `1` 经 `getBoolean` 转换。② `SELECT ... FROM 空表` 返回 0 行，execute 测试须先插行。③ 多捕获 `catch (RuntimeException | IOException e)` LUB 编译失败须拆 catch。④ `DiatomStatement.clearBatch()` 须声明 `throws SQLException` 才能被 PreparedStatement 覆写。⑤ 补齐 getResultSetHoldability/Type/Concurrency 等接口方法防编译缺漏。

**难度**：★★★☆☆

---

## P12 Web SQL 工具

**目标**：提供一个浏览器访问的 Web 界面（类似 phpMyAdmin / DBeaver Web），输入 SQL 执行并查看结果。

**前置**：P10（网络层 / HTTP 服务）、P8。

**核心知识点**：
- 后端 REST API：`POST /api/query`（SQL + 参数）、`GET /api/schema`（列库表/列）、`GET /api/explain`（EXPLAIN 输出）。
- 内嵌 HTTP 服务：复用 Netty（P10）或轻量内置 HTTP 服务器托管静态资源。
- 前端：单页 HTML/JS/CSS（原生 JS + `fetch`，无需构建工具链），查询编辑器 + 结果表格 + 执行耗时。
- 大结果集处理：`maxRows` 上限 + 分页/游标，避免 OOM。
- 可选：WebSocket 推送长查询进度、简单会话鉴权。

**核心类**：

```text
web/
├── WebServer.java            # 内嵌 HTTP 服务（复用 Netty）
├── api/
│   ├── QueryController.java  # POST /api/query → Executor
│   ├── SchemaController.java # 列库表 / 列信息
│   └── ExplainController.java# EXPLAIN 输出
├── dto/
│   ├── QueryRequest.java     # { sql, params, maxRows }
│   └── QueryResult.java      # { columns, rows, costMs, message }
└── static/
    ├── index.html            # 查询编辑器 + 结果表
    ├── app.js                # 前端逻辑（fetch 调 API）
    └── style.css
```

**JDK 8 注意**：
- JSON 序列化用 Gson / Jackson 2.x（兼容 Java 8），或手写极简 JSON。
- SQL 长度 / 频率做限制，防止误操作拖垮服务。
- 结果集分页：后端只返回当前页，前端表格虚拟滚动（可选）。
- 静态资源用 Netty `HttpServerCodec` 处理，简单路由即可。

**验收标准**：
- 浏览器打开页面可输入 `SELECT / INSERT / UPDATE / DELETE` 并查看结果与耗时。
- 能列出库表与列结构。
- 大结果集分页正确、不 OOM。
- （进阶）多会话隔离 / EXPLAIN 展示。

**实现要点（2026-08-17）**：
- **依赖**：`io.netty:netty-codec-http:4.1.101.Final`（复用 netty.version）+ `com.fasterxml.jackson.core:jackson-databind:2.15.4`（JDK8 基线，传递拉入 core/annotations），加入根 pom dependencyManagement 与 core pom（离线仓库 `D:\maven` 已验证全版本）。用户指定**用 Jackson 不用 Gson**。
- **包结构（web/）**：`Json`（单一线程安全 ObjectMapper，`FAIL_ON_UNKNOWN_PROPERTIES=false`；`byte[]` 默认 Base64）、`QueryRequest`（DTO：`sql` + `maxRows` 默认 1000）、`WebServer`（Netty HTTP，`HttpServerCodec` + `HttpObjectAggregator(8MB)`）、三个控制器：`QueryController`/`SchemaController`/`ExplainController`。静态资源在 `src/main/resources/web/`（`index.html`/`app.js`/`style.css`，原生 JS + `fetch`，无构建工具链），启动时读入内存（`Map<String,byte[]>`）。
- **路由**：`GET /`（index）、`GET /app.js`、`GET /style.css`；`POST /api/query`、`GET /api/schema`、`POST /api/explain`；未知路径 404。**SELECT 无 FROM 子句不被解析器支持**（`SELECT 1 AS x` 报 "expected keyword FROM"）——测试/前端须走真实表查询。
- **无状态请求 + 事务残留清理**：SQL 在 channel 的 EventLoop 线程内联执行（同 DatabaseServer 线程亲和模型）。每请求结束 `rollbackLeftover()`——若引擎实现 `TransactionalEngine` 且 `inTransaction()` 则主动 ROLLBACK，防止 `BEGIN` 残留跨请求污染同一 EventLoop 线程（Web 无会话概念）。**`TransactionalEngine.rollback()` 抛受检 `IOException`**，catch 须用 `Exception`（仅 catch RuntimeException 编译失败）。
- **EXPLAIN**：`Parser.parse(sql).toStringTree()` 输出 `SelectStmt[distinct=false]` 缩进树（类名是 `SelectStmt` 非 "SELECT"）。坏 SQL 仅报错不执行。
- **响应结构**：成功 DML `{ok,message,affectedRows,isQuery:false,costMs}`；成功 SELECT `{ok,isQuery:true,columns,types,rows(每行 Object[]→List),truncated,costMs}`（`maxRows` 截断 + `truncated` 标记防大结果集 OOM）；失败 `{ok:false,error[,line,col],costMs}`。
- **Main 子命令**：新增 `web`（`--host/--port/--db/--engine`，默认 127.0.0.1:9898）。
- **测试**：`WebServerTest` 12 例——用 JDK `HttpURLConnection` 连真实 `WebServer(port=0)`：静态资源/404/CREATE+INSERT+SELECT CRUD/UPDATE affectedRows/坏 SQL 与缺表错误/maxRows 截断/**BEGIN 遗留回滚（连续两次 BEGIN 均成功）**/schema 清单（列名/类型/主键/rowCount）/EXPLAIN 树与错误。
- **⚠️ 踩坑**：① `staticFiles` 是 WebServer 实例字段，HttpHandler 是 static 内部类无法引用，须经构造器传入。② HTTP 响应须显式设 `Content-Length` + `CONTENT-LENGTH` 头（keep-alive）。③ curl 冒烟测中文/引号 SQL 时注意 shell 转义（单引号串内 `\"` 会原样进 JSON）。

**难度**：★★★☆☆

---

## P13 数据权限管理（认证 + 授权 + RLS + 脱敏） `[x]` 已完成

**目标**：建立完整的"用户-角色-权限"体系：用户认证登录；`GRANT/REVOKE` 表级/列级授权；行级安全（RLS）与列脱敏；所有访问入口（SQL 直连 / JDBC / Web / 网络层）统一接入校验。权限动作覆盖 **读（SELECT）**、写（INSERT/UPDATE/DELETE）及可选的 DDL（CREATE/DROP/ALTER）。

**前置**：P7（解析器，解析 GRANT/REVOKE）、P8（执行器，执行时校验）、P9（事务）、P10-P12（网络 / JDBC / Web 接入认证）。

**核心知识点**：
- 认证（Authentication）：
  - 用户账户（`system_users`：user_id、user_name、password_hash、status），密码用 **PBKDF2** 哈希存储，不存明文。
  - 登录会话：Web 颁发 token；JDBC 连接内做 user/password 认证；会话绑定到连接/线程。
- 授权（Authorization）：
  - 权限模型：**用户（USER）→ 角色（ROLE）→ 权限（PRIVILEGE）**。
  - 权限粒度：库级 / 表级 / 列级 × 动作 `SELECT`（读）/ `INSERT` / `UPDATE` / `DELETE`（写）。
  - `GRANT/REVOKE` 语句解析 + 权限目录（`system_privileges`），用户/角色/权限可持久化到 system 库。
  - 校验时机：解析后（语句权限）→ 执行前（表/列权限）→ 扫描时（无权列自动裁剪）。
- 行级安全 RLS（Row-Level Security）：
  - 行过滤策略（`system_policies`：table、谓词、适用范围）。
  - 执行时把策略谓词 **AND 进 WHERE（谓词下推）**，对所有引擎（row/column）统一生效，与 MVCC 快照兼容。
- 列脱敏（Masking）：
  - 列掩码规则（`system_masks`：column、mask_type），在**投影阶段**替换返回列值，不改底层存储。
  - 常见掩码：全掩（`***`）、部分保留（手机号 `138****8000`）、哈希化。

**核心类**：

```text
auth/
├── system/
│   ├── User.java                # 用户（id, name, passwordHash, roles）
│   ├── Role.java                # 角色（name, privileges）
│   ├── Privilege.java           # 权限（object: db.table.column × SELECT/INSERT/UPDATE/DELETE）
│   └── Policy.java              # RLS 谓词 / 掩码规则
├── UserManager.java             # 用户/角色/权限 CRUD（持久化到 system 库）
├── Authenticator.java           # 登录校验（PBKDF2 密码哈希 + SecureRandom token）
├── SessionContext.java          # 当前连接/线程绑定的用户与会话（ThreadLocal）
├── AccessChecker.java           # 权限校验：checkTable / checkColumn / checkAction（含 SELECT 读权限）
├── RlsFilter.java               # 行级过滤（谓词 AND 进执行计划）
├── Masker.java                  # 列脱敏（投影阶段替换值）
└── sql/
    ├── GrantParser.java         # GRANT/REVOKE 语句解析（复用 P7 Parser）
    └── GrantExecutor.java       # 执行 GRANT/REVOKE 更新权限目录
```

**JDK 8 注意**：
- 密码哈希用 `javax.crypto` 的 PBKDF2（`PBEKeySpec` + `SecretKeyFactory`，算法 `PBKDF2WithHmacSHA256`），Java 8 内置。
- 会话 token 用 `SecureRandom` 生成；`SessionContext` 用 `ThreadLocal`，线程池下必须 `remove()` 防泄漏。
- 权限目录作为 system 库的表存储，复用 row_mem/row_disk 引擎，启动时加载到内存缓存。
- RLS 谓词必须做**参数绑定/白名单化**，防止注入。
- 读（SELECT）权限是基础权限，任何查询入口（点查/扫描/聚合）执行前都先过 `AccessChecker`。

**验收标准**：
- 登录成功才能执行 SQL；错误密码被拒；会话超时失效。
- `GRANT SELECT ON t TO role` 后生效：授权用户可读，未授权用户 `SELECT` 被明确拒绝（读权限校验）。
- 列级权限：无权列在 `SELECT` 中报错或自动裁剪。
- RLS：同一张表不同用户只看到各自允许的行，且与并发事务/MVCC 快照一致。
- 脱敏：有掩码的列返回脱敏值，底层存储不变。
- JDBC、Web、CLI 三种入口的认证与权限行为一致。

**难度**：★★★★☆

---

## P14 字符集与排序规则管理（完整版）`[x]` 已完成

**目标**：建立完整的字符集体系——Charset 抽象与多字符集编解码、库/表/列三级字符集与排序规则（Collation）元数据、`CREATE TABLE ... CHARACTER SET/COLLATE` 语法、collation 感知的比较与排序、`CONVERT()` 转换函数、JDBC/连接级字符集协商。**同时重构 P0 的 type 层（Field / Schema 引入字符集），让后续列存引擎从一开始就感知字符集。**

**前置**：P0（type 层重构：Field/Schema 引入字符集与 collation）、P7（解析 `CHARACTER SET` / `COLLATE` / `CONVERT()`）、P8（执行器按 collation 比较与排序）、P10-P11（网络/JDBC 连接字符集协商）。

**核心知识点**：
- 字符集抽象：
  - `CharsetRegistry`：字符集注册表（UTF-8 / UTF-16 / GBK / ASCII / ISO-8859-1），提供编解码服务。
  - `CharsetCodec`：`byte[] encode(String)` / `String decode(byte[])`，按字符集编解码。
  - 全库默认字符集 + 库/表/列三级覆盖（对齐 MySQL）。
- 元数据：
  - `system_charsets` / `system_collations`：系统目录记录每个库/表/列的 charset + collation。
  - `Schema.Column` 增加 `charset` + `collation` 字段。
- 排序规则 Collation：
  - `binary`：按字节序（等价于无 collation）。
  - `_ci`：大小写不敏感（如 `utf8_general_ci` / `gbk_chinese_ci`）。
  - `locale`：locale 感知排序（如中文字典序）。
  - 用于 WHERE 比较、ORDER BY、GROUP BY、JOIN 键、B+ 树键比较。
- 转换：
  - `CONVERT(str USING charset)` / `CAST(str AS charset)` 函数。
  - 写入时按目标列字符集编码，必要时转换。
- 协议协商：
  - JDBC / 网络连接握手参数 `character_set`；结果集按连接字符集返回。
  - 客户端与服务器字符集不一致时自动转换。

**核心类**：

```text
type/charset/
├── CharsetRegistry.java     # 字符集注册表（UTF-8/UTF-16/GBK/ASCII...）
├── CharsetCodec.java        # byte[] encode / decode（复用 JDK Charset）
├── Collation.java           # 排序规则接口
├── CollationBinary.java     # 按字节序比较
├── CollationCi.java         # 大小写不敏感比较
├── CollationLocale.java     # locale 排序（中文字典序）
├── CharsetMeta.java         # 库/表/列级 charset + collation 元数据
└── StringComparator.java    # 按 collation 比较两个字符串（B+树/ORDER BY/JOIN 用）
```

**JDK 8 注意**：
- 用 `java.nio.charset.Charset.forName` 复用 JDK 内置编解码（GBK / UTF-16 / ISO-8859-1 均内置），不自造编码器。
- collation 比较用 `java.text.Collator`（locale 排序）；大小写折叠需指定 `Locale`（避免土耳其 i 问题）。
- 非法字节序列解码用 `CharsetDecoder` 的 `CodingErrorAction.REPORT` 报错，避免静默替换产生乱码。
- 协议层握手参数用现有 `BufferHelper` 序列化，追加 charset 名字符串。

**验收标准**：
- 列声明 `VARCHAR(100) CHARACTER SET gbk` 后 GBK 字节正确编解码，UTF-8 数据写入自动转换。
- `ORDER BY` 在 `_ci` collation 下忽略大小写；locale collation 下中文按字典序。
- `CONVERT('中文' USING utf8)` 正确转换。
- JDBC 连接指定 `character_set=gbk` 后读写均按 GBK 正确返回。
- B+ 树键比较在 collation 下与排序保持一致（索引查找与 ORDER BY 一致）。

**难度**：★★★★☆

---

## P15 col_mem 内存列存引擎

**目标**：实现 **col_mem**（内存列式，对标 db.md §16.4）：列数组 + Delta 行缓冲，支持向量化友好扫描。

**前置**：P4、P8、P14。

**核心知识点**：
- 列式组织：每列一个连续原生数组（`int[]` / `long[]` / `byte[][]`）。
- Delta 行缓冲：高频写入先落行缓冲，后台批量合并到列数组保持连续性。
- PK 索引：pk → row_id，点查走索引取 `arr[row_id]`。
- 分析查询：遍历列数组，SIMD 友好（Java 8 无显式 SIMD，但顺序遍历 + 数组缓存友好已足够）。
- 持久化：Snapshot 直接 dump 原生数组（极快）+ AOF。

**核心类**：

```text
engine/column/
├── ColumnMemoryEngine.java  # col_mem 实现
├── ColumnArray.java         # 单列数组封装（type + Object/int[]/long[] + append）
├── ColumnMeta.java          # 列元数据（name/type/offset）
├── RowBuffer.java           # Delta 行缓冲（承接高频写入）
├── ColumnMerger.java        # 把 RowBuffer 批量合并进列数组
├── PkIndex.java             # pk → row_id 映射
└── ColumnSnapshot.java      # 原生数组直接 dump + 恢复
```

**JDK 8 注意**：
- 用基本类型数组（`int[]`/`long[]`）而非 `List<Integer>`，避免装箱 GC。
- 列数组扩容用 `System.arraycopy` + 预分配（容量翻倍），减少复制。
- 列数组可用 `DirectByteBuffer` 堆外分配绕过 GC（进阶）。

**验收标准**：
- 点查走 PK Index 正确。
- 分析查询（如 `SUM(amount) WHERE age > 18`）遍历列数组结果正确。
- 高频写入进 Delta，查询能实时合并看到最新数据。
- 与 row_mem 对比：扫描聚合性能明显占优。

**难度**：★★★★☆

---

## P16 col_disk 磁盘列存引擎

**目标**：实现 **col_disk**（磁盘列式，对标 db.md §4-10）：Base Block + Delta + Compaction + Delete Bitmap + Manifest，最完整的引擎。

**前置**：P1、P3、P5、P14、P15。

**核心知识点**（逐条对应 db.md §4-§10）：
- Base Block：稳定列块，块级压缩 + Zone Map / Bloom Filter。
- Delta 层：Delta MemTable（内存）→ Delta Block（列式小块）。
- PK Index：pk → {block_id, row_ordinal, version, deleted}。
- Delete Bitmap：标记 Base 旧行失效，避免高频重写。
- 查询：分析查询合并 Base + Delta（同 pk 按 version 取最新）；点查走 PK Index。
- Compaction：Base + Delta + Delete Bitmap → 新 Base，原子切换 Manifest。
- 列压缩：RLE / Delta / Dictionary 编码。

**核心类**：

```text
engine/column/
├── ColumnDiskEngine.java     # col_disk 实现
├── base/
│   ├── BaseBlock.java        # 稳定列块 + 块元数据（min/max/row_count/zone_map）
│   ├── BlockReader.java / BlockWriter.java
│   └── ColumnEncoder.java    # RLE / Delta / Dictionary 压缩
├── delta/
│   ├── DeltaMemTable.java    # 内存写入层（复用 RowBuffer）
│   ├── DeltaBlock.java       # 列式小块
│   └── DeltaFlusher.java     # 定时/阈值刷盘
├── index/
│   ├── PkIndex.java          # pk → location + version + deleted
│   └── DeleteBitmap.java     # base 行失效位图
├── version/
│   └── Manifest.java         # 版本目录（原子切换指针）
├── compaction/
│   └── Compactor.java        # 后台合并任务
└── query/
    └── MergeReader.java      # 查询时合并 Base + Delta
```

**JDK 8 注意**：
- Manifest 原子切换用"写临时文件 + `Files.move(ATOMIC_MOVE)` + `volatile` 指针"。
- 压缩编码用 `byte[]` 手写实现，先做 RLE 和 Delta（最简单），Dictionary 后置。
- Compaction 用后台 `ScheduledExecutorService`，与查询并发安全（依赖 Manifest 快照）。
- 块大小建议 64K~1M 行（Base）、1K~64K 行（Delta）。

**验收标准**：
- 写入经 Delta 立即可见；分析查询合并 Base + Delta 结果正确。
- UPDATE/DELETE 用 Delete Bitmap + 新版本，点查返回最新。
- Compaction 后数据正确、旧版本被清理、新 Base 可查。
- 模拟崩溃恢复（Manifest + WAL）后数据一致。
- 大数据集下压缩率与扫描性能达标。

**难度**：★★★★★

---

## P17 优化器 CBO + 跨引擎 JOIN

**目标**：基于统计信息做基于代价的优化，并支持跨引擎 JOIN 的智能策略选择。

**前置**：P8、P4（多引擎）、P15、P16。

**核心知识点**：
- 统计信息：行数、列基数、min/max（可由引擎接口 `estimatedRowCount` 等提供，对应 db.md §18.4）。
- 代价模型：扫描代价、点查代价、连接代价（简单累加 I/O + CPU）。
- Join 策略自动选择：
  - 被驱动表有索引 → Index Nested Loop Join。
  - 小表驱动大表 → Hash Join（build 小表）。
  - 双方有序且大 → Merge Join。
- 驱动表选择：始终选小表/低代价表驱动。
- 跨引擎：引擎只提供 `scan` / `get(pk)`，JOIN 由执行引擎协调（db.md §18.1 Pull 模型）。

**核心类**：

```text
sql/
├── opt/
│   ├── CostModel.java         # I/O + CPU 代价估算
│   ├── StatManager.java       # 统计信息收集与缓存（ANALYZE）
│   ├── Planner.java           # AST → 逻辑计划 → 物理计划
│   ├── Rule.java              # 优化规则（谓词下推、列裁剪、join 重排序）
│   ├── JoinOrder.java         # join 顺序选择（小表优先）
│   └── PlanPrinter.java       # EXPLAIN 输出
engine/
└── EngineCapability.java      # hasIndex / estimatedRowCount / estimatedScanCost（db.md §18.4）
```

**JDK 8 注意**：
- 统计信息缓存用 `ConcurrentHashMap` + `AtomicLong`（统计版本）。
- 代价计算用 `long` 避免浮点误差；join 重排序用动态规划（数据量小时简单枚举）。
- 提供 `EXPLAIN` 打印计划树，便于调试优化器。

**验收标准**：
- `EXPLAIN SELECT ... FROM a JOIN b ON ...` 能输出选择后的计划。
- 小表驱动大表场景自动选择 Index Nested Loop，性能优于全扫描 Hash Join。
- 跨引擎（row_mem JOIN row_disk / col_disk）结果正确且策略合理。

**难度**：★★★★★

**完成情况（2026-08-18）**：
- 统计信息：`engine/EngineCapability`（`hasIndex` / `estimatedRowCount` / `estimatedScanCost`，含 DefaultEngineCapability 适配器）+ `sql/opt/StatManager`（行数缓存 + 失效版本）。
- 代价模型：`sql/opt/CostModel`（全表扫描 = 行数、点查 ≈ 1、Hash = build+probe、Index NLJ = 外+内、NLJ = 外×内；过滤选择性 EQ 0.1 / 比较 0.2 / 其余 0.5）。
- 物理计划：`sql/opt/PlanNode`（ScanNode 点查/下推过滤、FilterNode 残留谓词、NestedLoopJoinNode / HashJoinNode(buildLeft) / IndexNestedLoopJoinNode）+ `PlanPrinter`。
- Join 顺序：`sql/opt/JoinOrder` 贪心小表驱动（种子 = 最小估计行数；每步选最小接入代价；优先有连接边的表，交叉连接仅兜底）；策略选择：新表连接键是其主键列且二进制排序 → Index NLJ（`exec/operator/IndexNestedLoopJoinOp` 每外层行主键字节探针 `engine.get`）；否则等值 → Hash Join build 小表侧；无边 → 交叉 NLJ。
- 谓词分类：`Planner.classify` 合取子句 → 单表下推 / 双表等值连接边 / 残留过滤；**未被消费为连接步谓词的等值边回落到残留过滤**（多边时不丢谓词）。
- 单表：`WHERE pk = 常量` 主键点查（`detectPointKey`，常量求值失败回退扫描），其余谓词全量下推为 filter。
- `EXPLAIN SELECT ...`：TokenType.EXPLAIN + Parser `parseExplain` → `ExplainStmt`；执行器返回计划树文本（列 `plan`，每行一行）。
- 跨引擎：MixStorageEngine 按表路由 `scan`/`get`/`schema`/`rowCount`，优化器/算子统一接口，row_mem ⋈ col_disk 正确。
- 测试：OptimizerTest 7（EXPLAIN 形状/小表驱动/谓词下推/三表）+ CrossEngineJoinTest 3（row_mem⋈col_disk Hash/IndexNLJ/下推）+ ParserTest EXPLAIN 1。**全 reactor 625 测试全绿**。

---

## P18 数据同步 / 分库分表（进阶）

**目标**：实现行存 → 列存实时同步（CDC 思路，对应 db.md §1-15）与分片（db.md §24）。

**前置**：P16、P17、P10、P28（多库：分片按库路由的前提，先落多库再分片）。

**核心知识点**：
- CDC 事件流：捕获行存引擎的变更（WAL 监听）→ 写入列存 WAL → Delta MemTable → 更新 PK Index → Delete Bitmap。
- 幂等与顺序：`pk + version` 保证幂等；同 pk 按 version 顺序生效。
- 分片：分片键（hash/range）、分片元数据管理、跨分片查询。
- 双写 vs 异步同步：推荐异步 CDC（不阻塞主写入路径）。

**核心类**：

```text
sync/
├── CdcCapturer.java        # 监听行存 WAL 变更事件
├── SyncReplayer.java       # 事件重放到 col_disk（先写列存 WAL）
├── EventQueue.java         # 变更事件队列（同 pk 保序）
└── SyncStatus.java         # 同步位点（binlog/LSN 对应物）
shard/
├── ShardRouter.java        # 分片路由（hash(pk)）
├── ShardCatalog.java       # 分片元数据
└── CrossShardExecutor.java # 跨分片查询合并
```

**JDK 8 注意**：
- 事件队列用 `LinkedBlockingQueue` + 单线程消费者保证同 pk 顺序。
- 幂等键（pk+version）用 `ConcurrentHashMap` 去重。
- 分片元数据用 `volatile` + 原子切换（与 Manifest 一致）。

**验收标准**：
- 对 row_disk 的 INSERT/UPDATE/DELETE 自动同步到 col_disk，查询可见最新。
- 重复消费同一条事件不产生错误结果（幂等）。
- 两张表按分片键分布后，跨分片查询合并结果正确。

**难度**：★★★★★

---

## P19 集群：Raft + 主从复制（可选进阶）

**目标**：实现 Raft 共识、日志复制与读写分离（对应 db.md §27、§28）。

**前置**：P10、P5。

**核心知识点**：
- Raft：Leader 选举、日志复制、提交规则、安全性。
- 复制日志：统一复制日志（ReplLog），主从异步复制。
- 读路由：Proxy 识别读写，写→Leader、读→Follower；事务内读→Leader。
- 故障切换：Leader 变更、旧 Leader 降级重加入。

**核心类**：

```text
cluster/
├── raft/
│   ├── RaftNode.java         # Raft 节点状态机
│   ├── RaftLog.java          # 复制日志条目
│   ├── ElectionTimer.java    # 选举超时
│   └── Replicator.java       # 日志复制（gRPC/自定义协议）
├── proxy/
│   ├── Proxy.java            # 读写分离路由
│   └── RoutePolicy.java      # preferLeader / allowStale
└── members/
    ├── ClusterManager.java   # 成员管理与健康检查
    └── Failover.java         # 故障切换
```

**JDK 8 注意**：
- 定时器用 `ScheduledExecutorService` + 随机化选举超时。
- 网络用 Netty（P10）或 gRPC（需引入 `grpc-java`，其 Java 8 兼容）。
- 复制日志与 WAL 复用同一 `WalEntry` 格式，减少协议设计。

**验收标准**：
- 3 节点集群选出唯一 Leader；Leader 宕机后重新选举。
- 写操作复制到 Follower，读可路由到 Follower。
- 节点恢复后通过复制日志补齐数据。

**难度**：★★★★★（集群为进阶项，可放最后或跳过）

---

## P20 备份与恢复（全量/增量备份 + binlog + 时间点恢复 PITR/闪回） `[x]` 已完成

**目标**：补齐"数据库备份 + 二进制日志（binlog）+ 业务误操作回滚"三块能力。复用 P5 的 WAL 框架：把 WAL 基础设施（`WalEntry`/`WalWriter`/`WalReader`/`WalManager`/`Recovery`）扩展出**提交后 binlog**，并在此之上实现全量/增量备份与**时间点恢复（PITR）/ 闪回**——即 db.md §25.7「恢复与 Crash Safety」之外的业务级恢复（出事前时间点回滚，非事务级 rollback）。

**前置**：P5（WAL）、P6（row_disk）、P9（事务/MVCC）。

**核心知识点**：
- **三级恢复能力分层**（明确边界，避免和 P5 混淆）：
  1. **崩溃恢复（P5 已有）**：重启时 Redo 已提交 / Undo 回滚未提交 → "断电不丢数据"。
  2. **备份恢复**：物理备份（一致性数据文件快照 + binlog 位点）/ 逻辑备份（SQL dump）+ `RESTORE` 流程 → "整库回到过去某点"。
  3. **业务回滚（PITR/闪回）**：全量备份 + 重放 binlog 到目标时间点/LSN，撤销误删/误 UPDATE/DELETE → "业务误操作可回滚"。
- **binlog 与 WAL 的区别与复用**：WAL 是**崩溃恢复**日志（先写日志后写数据，含未提交事务）；binlog 是**已提交变更**的持久化序列（仅记 `COMMIT` 后的事务，面向备份/复制）。两者**复用同一 `WalEntry` 格式与 `WalWriter`/`WalReader` 基础设施**，但 binlog 用独立段文件、带位点/时间戳、按保留策略长期保留。
- **全量备份（Full Backup）**：加全局读锁冻结写路径 → 刷 Checkpoint → 拷贝数据文件 → 记录 binlog 位点（`backup position`）→ 解锁。位点保证备份一致性与增量接续点。
- **增量备份（Incremental Backup）**：只备份上次全量/上次增量之后的 binlog 段；恢复时 = 最近全量 + 依次重放增量段。
- **时间点恢复（PITR）**：`RESTORE` 全量备份 → 重放 binlog 段到目标时间/LSN（binlog 记录头带提交 wall-clock 时间戳，可按时间过滤）；目标点之后已提交但超时的事务不重放。
- **闪回（Flashback，可选）**：反向解析 binlog 生成补偿操作（INSERT↔DELETE、UPDATE 换旧值），或利用 P9 undo 段做表级闪回。
- SQL 命令（走 P8 执行器，可选）：`BACKUP DATABASE ... TO 'dir'` / `RESTORE DATABASE ... FROM 'dir' [TO TIME '...']` / `FLASHBACK TABLE ... TO BEFORE ...`。

**核心类**：

```text
backup/
├── Binlog.java                 # binlog 记录：复用 WalEntry(type=COMMIT + 行变更 + 提交时间戳)
├── BinlogManager.java          # binlog 生命周期 + 位点分配（复用 WalManager）
├── BinlogPurger.java           # 按保留窗口/大小清理已备份的 binlog 段
├── FullBackup.java             # 全量备份：数据文件快照 + backup position
├── IncrementalBackup.java      # 增量备份：自上次全量后的 binlog 段
├── Restore.java                # 恢复：全量 + binlog 重放到目标位点/时间
├── PointInTimeRecovery.java    # PITR：回放到指定时间/LSN
└── Flashback.java              # 闪回：反向解析 binlog 生成补偿操作（可选）
```

**JDK 8 注意**：
- 直接复用 P5 的 `WalEntry`/`WalWriter`/`WalReader`（`FileChannel.force(true)`、定长记录头、torn write 尾部跳过），**不要另起炉灶**；binlog 段文件命名带 `[起始LSN, 结束LSN]/时间区间`，便于增量与清理。
- 全量备份一致性最简实现：全局读锁（P9 已有锁体系）冻结写 → 刷 Checkpoint → 拷贝文件 → 记位点 → 解锁；先保证正确，再优化成在线备份。
- 位点用 **单调 LSN + wall-clock 时间双轨**：恢复按 LSN 精确、按时间语义化（binlog 记录头带提交时间戳）。
- 备份/恢复流程做成可测试的确定性操作，提供 `BackupTest`：模拟"误删表 / 批量 UPDATE 改错值"后 PITR，并随机中断验证。

**验收标准**：
- 全量备份 + `RESTORE` 恢复到备份点，数据与备份时一致（含 binlog 位点续接）。
- 模拟误操作（误删表 / 批量 UPDATE 错值）后，`RESTORE ... TO TIME` 恢复到误操作**之前**的时间点，数据正确。
- 增量备份只拷贝全量之后的 binlog 段；全量 + 增量重放后数据一致。
- binlog 按保留策略自动清理；对已清理旧位点的 PITR 有明确报错。
- P5 的 `CrashTest` 与 P20 的 `BackupTest` 均通过；崩溃恢复与业务回滚互不干扰。

**难度**：★★★★★（复用 WAL 框架后，工作量集中在备份一致性与回放正确性）

---

## P21 扩展 SQL 能力（方言 + 视图 + 存储过程 + 触发器 + UDF）

**目标**：在 P7/P8 的基础 SQL 之上补齐生产级 SQL 能力——**SQL 方言抽象层**（可切换 MySQL/PG 语法风格）、**视图**（含可更新视图与物化视图）、**存储过程**（变量/流程控制/参数/异常）、**触发器**（DML 触发 + NEW./OLD. 行引用）、**自定义函数 UDF**。让 DiatomDB 的 SQL 能力对齐常见商业/开源数据库。

**前置**：P7（解析器：扩展语法分支与方言开关）、P8（执行器：存储过程/触发器的执行框架与表达式求值）、P9（事务与锁：触发器/存储过程在事务内执行、异常回滚）、P13（权限：对视图/存储过程/触发器/UDF 的授权）。

**核心知识点**：
- SQL 方言抽象（Dialect）：
  - `Dialect` 接口：关键字映射（标识符引号 `\`\`/`"`/`[]`、大小写）、类型映射（`INTEGER`/`INT4`、`VARCHAR(n)`/`TEXT`）、字符串转义、`LIMIT/OFFSET` 语法、注释风格（`--`/`#`/`/* */`）、内置函数名映射。
  - `DialectRegistry`：注册 `mysql` / `postgres` / `diatom`（默认原生）。词法器可配置关键字集与分隔符，语法器在少数分支查方言开关 —— **只做语法微调，不重写解析器**。
- 视图 VIEW：
  - `CREATE VIEW v AS SELECT ...`：视图 = 命名子查询 + 列投影；查询时视图**展开**（view merging 进外层查询）或物化。
  - 可更新视图（简单视图对基表 `INSERT/UPDATE/DELETE` 级联到基表）；`WITH CHECK OPTION` 阻止越界更新。
  - 物化视图（可选）：`REFRESH MATERIALIZED VIEW`，落地为实体表，定期/手动刷新。
  - 元数据存 system 库（`system_views`：name、definition SQL、columns、base tables）。
- 存储过程：
  - `CREATE PROCEDURE p(...)`：`BEGIN...END` 块，支持局部变量（`DECLARE`）、参数（IN/OUT/INOUT）、赋值（`SET`/`:=`）、流程控制（`IF/ELSE`、`CASE`、`WHILE`、`LOOP`、`REPEAT`、`LEAVE/ITERATE`）、异常（`SIGNAL/RESIGNAL` + `DECLARE HANDLER`）。
  - 独立于查询执行器的**语句解释器**（解释执行 AST，不做 JIT，先保证正确）；支持 DML/DDL/查询。
  - `CALL p(args)` 调用；IN/OUT/INOUT 传参；嵌套调用与递归（栈深度上限）。
- 触发器：
  - `CREATE TRIGGER trg BEFORE|AFTER INSERT|UPDATE|DELETE ON t FOR EACH ROW ...`。
  - `NEW.`/`OLD.` 行引用（更新前后伪行）；`BEFORE` 触发器可修改 `NEW` 值（默认值填充/校验/审计字段）。
  - 触发器与事务：在触发语句的**同一事务**内执行，失败回滚整条语句（配合 P9）。
  - 递归/级联触发器保护（`max_trigger_depth` 上限）。
- 自定义函数 UDF：
  - SQL 函数：`CREATE FUNCTION f(x INT) RETURNS INT ... RETURN expr`（纯 SQL 表达式/复合块）。
  - 注册进 `FunctionRegistry`，与内置函数（`NOW()`/`RAND()`、聚合）同一调用约定；解析器/优化器解析函数调用时查注册表。
  - `DETERMINISTIC` 确定性标记可缓存/下推到列存引擎向量化执行。

**核心类**：

```text
sql/dialect/
├── Dialect.java                 # 方言抽象：关键字/类型/字面量映射、语法微调
├── DialectRegistry.java         # mysql / postgres / diatom 注册与选择
└── SqlDialectFactory.java
sql/object/
├── View.java                    # 视图定义（name, definitionSql, columns, baseTables）
├── ViewManager.java             # CREATE/ALTER/DROP VIEW + 查询时视图展开
├── MaterializedView.java        # 物化视图（可选）：实体表 + REFRESH
├── Procedure.java               # 存储过程 AST（参数/变量/流程控制/异常处理）
├── ProcedureExecutor.java       # 存储过程解释执行器
├── Trigger.java                 # 触发器（时机 × 事件 × 行级）
├── TriggerManager.java          # CREATE/DROP TRIGGER + 触发调度（NEW./OLD. 行绑定）
├── Udf.java                     # 自定义函数（SQL 函数定义）
└── FunctionRegistry.java        # 内置 + UDF 统一注册表（含 DETERMINISTIC 标记）
```

**JDK 8 注意**：
- 存储过程/触发器用**解释执行**（AST 解释器），不生成字节码/不 JIT；先保证语义正确，性能后续优化。
- 方言层只做词法/语法微调与类型/字面量映射，词法器可配置关键字集与分隔符，**不重写整个解析器**。
- 触发器的 `NEW.`/`OLD.` 通过行快照绑定到执行上下文（复用 P4 的 `Row`）；`BEFORE` 修改 `NEW` 只影响内存行，提交前由 WAL（P5）落盘。
- 存储过程异常处理用 Java 异常/错误码映射 + 调用栈深度上限（如 1024），防递归爆栈。
- UDF 表达式复用 P8 的表达式求值器；聚合型 UDF 可选（分组内累加器）。
- 视图/存储过程/触发器/UDF 定义持久化到 system 库，重启后仍存在。

**验收标准**：
- `SET dialect=mysql` 后同一 SQL 文本按 MySQL 风格解析执行（如反引号标识符、`LIMIT`）；切到 `postgres` 行为正确；默认 `diatom`。
- `CREATE VIEW v AS SELECT ...` 可查询；简单视图可 `INSERT/UPDATE/DELETE` 级联到基表；`WITH CHECK OPTION` 阻止越界更新；物化视图 `REFRESH` 后查询正确。
- 存储过程支持 `DECLARE/IF/WHILE/SET/CALL`，含 `OUT` 参数与嵌套调用；`SIGNAL` 抛错可被 `DECLARE HANDLER` 捕获。
- 触发器：`BEFORE/AFTER` + 三种 DML 触发时机正确，`NEW.`/`OLD.` 值正确；`BEFORE` 修改 `NEW` 生效；触发器内异常回滚整条语句。
- UDF：`CREATE FUNCTION ... RETURN ...` 可像内置函数一样在 `SELECT/WHERE` 中使用；`DETERMINISTIC` 标记生效。
- 以上对象重启后仍存在，且 P13 权限可对其授权/拒绝。

**难度**：★★★★★

---

## P22 完整 DDL（DROP / ALTER / TRUNCATE / 索引 / RENAME）`[x]` 已完成

**目标**：把 DDL 语句补完备。当前引擎层（catalog 原子重写 + 二级索引 API + WAL DDL 记录）与
P6/P8 已有 `CREATE TABLE`，但 SQL 面只支持建表，缺 `DROP TABLE`、`ALTER TABLE`、
`TRUNCATE`、`CREATE INDEX`/`DROP INDEX`、`RENAME` 等常用 DDL。本阶段补齐全部 DDL
语法、执行与持久化，让"改表结构 / 删表 / 加索引"等运维操作可从 SQL 完成。

> **2026-08-18 收尾验收**：575 测试全绿（core 513 + protocol 31 + jdbc 31）。
> - 引擎层：`StorageEngine` 加默认 throw 的 `truncate/renameTable/alterTable/createIndex/dropIndex`；
>   `WalEntry.Type` 追加 TRUNCATE/ALTER_TABLE/RENAME_TABLE（CREATE_INDEX/DROP_INDEX P6 已有）；
>   `RowCodec` 编解码 `encodeAlterOps/decodeAlterOps`。
> - row_disk：**WAL 权威恢复**（restore 删全部树文件 → 全量重放含 DDL 记录 → 重建二级索引）；
>   `AlterOp`/`SchemaMigration`（applyOps/migrateRow/validateAgainst）共享；`rebuildIndexesFor`
>   列重命名跟随 + 删列丢弃索引；RENAME 迁移 recoveryIndexDefs 键 + 移聚簇/索引树文件。
> - row_mem：live `truncate/renameTable/alterTable` + applyWal 新 DDL 分支；Snapshot 升级 v2
>   以 **LSN 水位（snapshotLsn）** 替代字节偏移，恢复时跳过 `lsn <= 水位` 记录，使非幂等
>   ALTER_TABLE 重放收敛；并修复「快照截断后 LSN 从 1 重编号导致数据丢失」的水位参与计数 bug。
> - row_mvcc：`truncate`（版本链清空）+ `renameTable`（换表名保留版本链）。
> - Executor：6 种新语句分发 + `ddlCommit()`（DDL 隐式提交未决事务，MySQL 语义）+ `resolveColumn`
>   重载（ADD/MODIFY 列继承表默认 charset/collation）。
> - 测试：`RowDiskDdlTest` 16（TRUNCATE/RENAME/ALTER×迁移-校验-索引-崩溃重建）+ `ExecutorDdlTest`
>   17（SQL 级全套双引擎 + row_mvcc truncate/rename + DDL 隐式提交 + 索引仅 row_disk）。

**前置**：P6（引擎 catalog/索引/WAL DDL 记录）、P7（解析器扩展语法分支）、P8（执行器 DDL 分发）、
P9（事务内 DDL 语义）、P14（列字符集/排序规则元数据随 ALTER 迁移）。

**核心知识点**：
- 语句集与解析：
  - `DROP TABLE t`：删表 = 删 catalog 元数据 + 删聚簇树/索引树文件 + 记 DROP_TABLE WAL。
  - `ALTER TABLE t ADD COLUMN c INT` / `DROP COLUMN c` / `MODIFY COLUMN c ...` / `RENAME COLUMN`。
  - `TRUNCATE TABLE t`：清空数据但保留表结构（聚簇树重建，size 归零，WAL 记 TRUNCATE）。
  - `CREATE INDEX idx ON t (col)` / `DROP INDEX idx ON t`：复用 P6 `RowDiskEngine.createIndex/dropIndex` 引擎 API，补 SQL 语法与解析。
  - `RENAME TABLE a TO b` / `ALTER TABLE t RENAME TO u`。
- 执行与持久化：
  - DDL = catalog 重写（临时文件 + fsync + 原子 rename，沿用 P6 崩溃安全模式）+ WAL 记录（WalEntry.Type 扩展 ADD_COLUMN/DROP_COLUMN/TRUNCATE/RENAME…，ordinal 追加在枚举末尾保兼容）。
  - 列类型/长度变更需**行迁移**（聚簇树全量重写或按行转换）；`MODIFY` 只允许安全扩变（长度加大、无符号位不变）时原地，否则重建。
  - 列字符集/排序规则变更联动 P14：`ALTER ... MODIFY c VARCHAR(100) CHARACTER SET gbk` 时按新字符集重编码既有数据。
- 事务语义（对齐 MySQL 简化）：DDL **隐式提交**当前事务（引擎级 DDL 即提交边界）；row_mem 无落盘，DDL 直接改内存 catalog。

**核心类**：

```text
sql/ast/
├── DropTableStmt.java           # DROP TABLE
├── AlterTableStmt.java          # ALTER TABLE：ADD/DROP/MODIFY/RENAME COLUMN、RENAME TO
├── TruncateStmt.java            # TRUNCATE TABLE
├── CreateIndexStmt.java         # CREATE INDEX（引擎 API 已就绪）
├── DropIndexStmt.java           # DROP INDEX
exec/
├── DdlExecutor.java             # DDL 统一分发（catalog 变更 + 行迁移 + 索引重建）
└── executor 内 DDL 分支         # 复用 P8 Executor 调度
storage/engine/                  # 引擎补 dropTable/truncate/alterColumn 能力
```

**JDK 8 注意**：
- `ALTER TABLE` 的列迁移用流式读写（聚簇树扫描 + 逐行重编码/重写），大表避免一次性载入内存。
- catalog 重写沿用"临时文件 + 原子 rename"（P6），崩溃任一点重开一致。
- 索引树文件随 `DROP TABLE`/`DROP INDEX` 删除；删除前先 close 释放文件句柄（Windows 上尤须注意）。

**验收标准**：
- `DROP TABLE` / `TRUNCATE TABLE` / `RENAME TABLE` 可执行，重启后 catalog 一致、数据正确。
- `ALTER TABLE ADD/DROP/MODIFY/RENAME COLUMN` 生效；`MODIFY` 改长度/类型安全迁移既有行（含 GBK 列重编码）。
- `CREATE INDEX` / `DROP INDEX` 以 SQL 执行（引擎 API 已就绪），索引与数据一致，P6 二级索引查询正确。
- DDL 与事务：隐式提交语义正确；崩溃恢复后 DDL 变更不丢、不残留半迁移状态。

**难度**：★★★★

---

## P23 序列与自增主键（SEQUENCE + AUTO_INCREMENT）

**目标**：提供**序列对象**（`CREATE SEQUENCE` / `NEXT VALUE FOR`）与**自增主键列**
（`AUTO_INCREMENT` 列属性，INSERT 省略自动生成递增值），并对齐 MySQL/PG 的
`LAST_INSERT_ID()` / `CURRVAL` 语义。自增主键 = 表的隐式序列，二者统一实现。

**前置**：P7（解析 `CREATE SEQUENCE` / `AUTO_INCREMENT` / `NEXT VALUE FOR` / `LAST_INSERT_ID()`）、
P8（执行器：INSERT 省略自增列时取值、表达式求值）、P9（事务：序列值不回滚的并发语义）、
P22（DDL 完备化：`DROP TABLE` 级联删序列、`ALTER` 增删自增属性）。

**核心知识点**：
- 序列 SEQUENCE：
  - `CREATE SEQUENCE s START WITH 100 INCREMENT BY 5 MINVALUE ... MAXVALUE ... CYCLE/NOCYCLE`。
  - `NEXT VALUE FOR s`（别名 `NEXTVAL('s')`）在表达式中取值；`CURRVAL` 返回当前会话最近值。
  - 持久化：序列当前值落 WAL / 序列对象文件，重启后延续（**不重复分配**）。
- 自增主键 AUTO_INCREMENT：
  - 列定义 `id BIGINT AUTO_INCREMENT PRIMARY KEY`；INSERT 省略该列（或显式 `NULL`）时自动生成递增值。
  - 实现 = 每表一个隐式序列；分配器批量缓存（如一次取 100 个，进程内 AtomicLong 分配），写 WAL 只记水位。
  - 显式插入冲突：`INSERT id = 100` 时序列水位抬升到 `max(水位, 100)+1`（对齐 MySQL 行为）。
  - `LAST_INSERT_ID()`（连接级会话变量）返回本会话最后生成的 id；多连接互不串扰。
- 并发与事务：
  - 分配用 `AtomicLong` + 预取批次，并发不重复；**序列值不随事务回滚**（MySQL/PG 语义，避免 ABA）。
  - row_mem/row_mvcc 内存序列 + WAL 水位；row_disk 序列持久化到 catalog / 独立序列文件。
  - 无显式事务时 INSERT 自动事务内分配一次；多行 INSERT 连号分配。

**核心类**：

```text
sql/ast/
├── SequenceStmt.java            # CREATE/DROP SEQUENCE
├── NextValueForExpr.java        # NEXT VALUE FOR s 表达式
└── CreateTableStmt 扩展          # ColumnDef 增 autoIncrement 布尔
exec/sequence/
├── Sequence.java                # 序列（start/increment/min/max/cycle/当前值）
├── SequenceManager.java         # 名称→序列注册表（持久化 + WAL 水位）
├── SequenceAllocator.java       # AtomicLong 批量预取分配器
└── IdentityColumn.java          # 表自增列（隐式序列 + LAST_INSERT_ID 会话态）
```

**JDK 8 注意**：
- 序列值用 `long`；批量预取 + `AtomicLong`，避免每行同步（写多场景）。
- WAL 记录序列分配水位（每批一次），崩溃后从水位恢复，保证不重复。
- `LAST_INSERT_ID` 为连接级会话变量（复用 P10 `Session`/P9 `TransactionContext` 的会话态存储）。

**验收标准**：
- `CREATE TABLE t (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR) `；`INSERT` 省略 id → 自动 1、2、3…；显式插入后水位抬升不重复。
- `LAST_INSERT_ID()` 返回本连接最后一次自动生成的主键；多连接各自独立。
- `CREATE SEQUENCE s START WITH 100 INCREMENT BY 5`；`NEXT VALUE FOR s` 依次 100、105、110…；`CURRVAL` 正确。
- 重启后序列/自增水位延续（不重复分配）；并发分配无重复。
- 事务回滚**不**回退已分配的序列值；`DROP TABLE` 级联删除隐式序列。

**难度**：★★★★

---

## P24 混合模式 mix（行式 + 列式同库，mem / disk 变体）

**目标**：让**行式表与列式表共存于同一个数据库**，每种形态分 **mem 与 disk** 两种，
即表级 `ENGINE=row_mem / row_disk / col_mem / col_disk` 四选一。是 P17 跨引擎
JOIN 的前提（行式 + 列式联合查询需要 mix 模式 + mem 配合）。

**来源**：用户 2026-08-18 提出——「p17 做的话需要一个前提，加一个 p24 增加 mix 模式……
行式表列式表存在相同的库里，也分为两种，一种是 mem 一种是 disk，配置在启动的时候可以加参数，
建库的时候也可以指定是行式/列式还是混合式；mix 模式下 ddl create table 也应该可以指定行式还是列式」。

**前置**：P4（row_mem）、P6（row_disk）、P15（col_mem）、P16（col_disk）、P8（执行器多引擎路由）。

**核心知识点**：
- 三种库模式：`ROW`（仅行式）、`COLUMN`（仅列式）、`MIX`（行列式共存）。启动参数（如
  `--db-mode mix` / 配置文件 `db.mode=mix`）与建库（`CREATE DATABASE ... MODE=...`）都可指定。
- mix 模式下 `CREATE TABLE` 的 `ENGINE=` 子句生效：`ENGINE=row_mem / row_disk / col_mem / col_disk`；
  非 mix 模式沿用库默认引擎（与现状兼容：默认 row_mem / row_disk）。
- 引擎注册表按**表 → 引擎**路由：Catalog 表定义里持久化每张表的 engine；`Executor` 建/查/写
  时按表解析到对应引擎实例（多引擎实例并行存在于一个 Server/Executor）。
- 跨引擎读写一致性：同一库内不同引擎的表互不影响；跨引擎 JOIN（P17）在协调层拉取数据。
- 内存与磁盘混合：`row_mem`/`col_mem` 表与 `row_disk`/`col_disk` 表可在 mix 库中并存；
  `row_mem`/`col_mem` 本就经 AOF + Snapshot 持久化（P4/P15），重启不丢（非真正"易失"）。

**核心类**：

```text
config/
├── DbMode.java                    # ROW / COLUMN / MIX 枚举（fromName 解析，col 别名 column）
└── DbManager.java                 # create(mode, engineName, ctx)：MIX→MixStorageEngine；
                                   # ROW 仅 row_* / COLUMN 仅 col_*（ensurePrefix 校验），null 沿用 engineName
engine/
└── MixStorageEngine.java          # mix 协调器（非真实引擎）：open 时在 dbPath/<engine>/ 各 open 一个
                                   # 子引擎实例（EngineRegistry.create），tableEngine 路由表 →
                                   # 引擎；重启对子引擎 tableNames() 求并集重建路由；统一 SequenceFile
                                   # 管序列（dbPath/sequences.bin）
exec/
└── Executor 扩展                   # createTable(schema, stmt.engine()) 两参分派
```

**JDK 8 注意**：
- 多引擎实例各自持有 BufferPool/WAL/AOF，路径隔离（dbPath 下按引擎名分子目录 `dbPath/<engine>/`），避免文件互踩。
- 引擎路由**不需要 Catalog 存 engine 字段**：磁盘引擎自带 catalog 恢复各自表，open 时对子引擎
  `tableNames()` 求并集即可重建路由；内存引擎经 AOF 也自恢复。Executor 仅一处改动
  （executeCreateTable 传 `ENGINE=`）。
- `StorageEngine` 新增 `default createTable(Schema, String engineName)`：默认实现调用
  `validateEngineName`——单引擎模式 ENGINE= 与自身不一致抛 `engine 'x' not available in y mode`（对齐 MySQL）；
  mix 覆写为按表路由，未知/非子引擎名抛 `unknown or unsupported engine`。
- mix 默认子引擎 = `--db-mode mix` 未给 `--engine` 时用 row_mem（CLI 默认 row_mvcc 非 mix 子引擎，需显式换）。
- `--db-mode` 已接入 Shell / DatabaseServer / WebServer 的 main（与 `--engine` 组合，经 DbManager 分派）。

**验收标准**（2026-08-18 全绿，ExecutorMixTest 9 例）：
- 启动参数可指定 ROW / COLUMN / MIX（`--db-mode`，Shell/DatabaseServer/WebServer 均已接入）；
  mix 下 `CREATE TABLE ... ENGINE=row_mem / row_disk / col_mem / col_disk` 各建一张表，CRUD 各自正确。
- 非 mix 模式 `ENGINE=` 与库默认冲突时抛 `engine 'x' not available in y mode`；未知引擎名
  mix 抛 `unknown or unsupported engine`；DbManager ROW 拒绝 col_* / COLUMN 拒绝 row_*。
- 重启后表仍路由到正确引擎（对子引擎 `tableNames()` 求并集重建路由；磁盘走 catalog/WAL，内存走 AOF）。
- 行式表与列式表同库并存互不影响；为 P17 跨引擎 JOIN 提供 `scan`/`get` 统一视图。
- 引擎名大小写不敏感（`ENGINE=ROW_DISK` OK）；无 `ENGINE=` 走库默认引擎；AUTO_INCREMENT 在 mix 内任意引擎表可用。

**难度**：★★★★

---

## P25 内存引擎磁盘持久化（Redis 式两种模式）

**目标**：让内存引擎（`row_mem` / `col_mem`）像 Redis 一样支持**两种持久化模式**把数据固化
到磁盘：①**快照**（RDB 式，定时/按变更数全量落盘）；②**追加日志**（AOF 式，每次写追加重放日志）。
可配置参数开关；**mix 模式下必须开启**（行式 + 列式联合查询需要内存表持久配合）。

**来源**：用户 2026-08-18 提出——「p25 在 mem 模式下 diatom-db 应该也和 redis 一样有两种模式
可以吧数据持久化到 disk 上。这个是可配参数，如果是 mix 模式必须开启……可以扩展下 row_mem col_mem
参数还是要单独加参数，咋样都行，固化到 disk 上，下次启动需要重新加载，或者懒加载也行」。

**前置**：P5（WAL/AOF 帧格式与重放）、P4（row_mem 已内置 AOF + Snapshot + LSN 水位，P22 强化）、
P24（mix 模式下持久化必须开启）、P15（col_mem 需补持久化）。

**核心知识点**：
- 持久化配置（连接级/启动级参数）：`persistence.mode = none | snapshot | aof | both`
  （对齐 Redis `save` / `appendonly` 双开关）；可扩展 row_mem/col_mem 引擎参数或单独配置键。
- 快照模式（RDB 式）：定时/按变更阈值触发全量落盘；重启加载快照即恢复（row_mem 已有
  `Snapshot` v2 + LSN 水位，P22 已强化崩溃收敛）。
- 追加模式（AOF 式）：每次写先追加日志再改内存（P4/P5 已具备 `AofLog`/`WalEntry` 帧格式），
  重启重放日志恢复；**懒加载**：仅当访问某表时才从磁盘重放该表数据（大表避免启动全量加载）。
- mix 模式约束：`db.mode=mix` 时内存引擎表**必须**开启持久化（拒绝 `persistence.mode=none`）。
- 崩溃一致性：快照 + AOF 双模式组合时用 LSN 水位剪枝（P22 row_mem 已验证）；恢复幂等收敛。
- col_mem 持久化：按列段落盘（可整表重放或按访问列懒加载），与快照/AOF 两种模式一致。

**核心类（2026-08-18 落地）**：

```text
engine/
└── PersistenceMode.java           # NONE/SNAPSHOT/AOF/BOTH + fromName + KEY="persistence.mode"
engine/row/RowMemoryEngine         # open/restore/checkpoint/append 按模式分支（aofEnabled/snapshotAuto）
engine/column/ColumnMemoryEngine   # 同 row_mem 一套模式
engine/MixStorageEngine            # 拒 persistence.mode=none；把 config 下发给四个子引擎
shell|net|web 的 main              # --persistence none|snapshot|aof|both CLI 开关（经 DbManager 分派）
```

**实现要点（2026-08-18）**：
- 四种模式语义（对齐 Redis）：
  - `none` — 纯内存：不建 SequenceFile、不恢复磁盘数据，重启即失。
  - `snapshot` — RDB 式：restore 只读快照、不读 AOF；checkpoint = 只写快照；崩溃丢距上次快照变更。
  - `aof` — 纯 AOF：restore 快照为基 + 全量 AOF 重放（水位剪枝）；checkpoint = 只 `force`，**不写快照不截断**（AOF 是唯一数据源）。
  - `both`（默认）— 快照 + AOF：restore 快照 + LSN 水位剪枝重放；checkpoint = 快照 + 截断 AOF（P22 收敛）。
- 自动快照（`snapshot.mutations` / `snapshot.interval.seconds`）仅 `snapshot`/`both` 生效；`ensureOpen` 改判 `ctx != null`（snapshot/none 无 AOF 也视为已 open）。
- mix：`open()` 拒 `persistence.mode=none`（抛 "mix mode requires ... must not be 'none'"）；子引擎 context 用 `Builder().dbPath(sub).config(config)` 下发配置（否则子引擎拿空配置默认 both）。

**验收标准（2026-08-18 全绿，PersistenceModeTest 9 例）**：
- `persistence.mode=snapshot`：checkpoint 后重启数据完整，checkpoint 后变更崩溃即失；`=aof`：逐写追加，checkpoint 不写快照，重启全量重放一致。
- `=both`（默认）：快照 + AOF 组合，checkpoint 截断 AOF，重启恢复完整。
- `=none`：不写 AOF/快照文件，重启即失。
- mix 模式 + 内存引擎：`persistence.mode=none` 建库被拒绝；配置确实下发子引擎（aof-only 数据用 snapshot 模式重开不可见、用 aof 模式重开可见）。
- row_mem 与 col_mem 同一套四种模式各自生效。

**难度**：★★★★（四模式已落地；表级懒加载已作为 P25.2 落地，行级热冷分离 = P27 ★★★★★）

### 设计讨论：热冷分离 + TTL + 懒加载（2026-08-18 用户提出）

**问题**：内存引擎持久化到 disk 的数据如果很大（1G / 10G），启动全量加载慢（多表结构 + 行
反序列化）。用户提议：不一股脑加载——热数据在内存（带 TTL），冷数据在磁盘懒加载。

**方案分级（由简到繁）**：
1. **表级懒加载**（简单，推荐先做）：启动只加载「表目录 + schema」，不加载行数据；
   某表首次被访问时才从磁盘重放该表。代价：首次访问该表仍有冷启动延迟；但多表库启动
   只碰用到的表。适合「表多、每表不大」的场景。实现：AOF 按表分段/快照按表分文件 +
   `AtomicBoolean loaded` 守卫。
2. **行级热冷分离**（中）：把表数据拆成「内存热区（LinkedHashMap + TTL/LRU）+ 磁盘冷区
   （seekable KV，如 VarBTree）」。访问命中热区直接返回；未命中从冷区读取并提升入热区
   （并更新 TTL）；后台线程扫描把超 TTL 的行从热区刷回冷区。**关键前提：冷区必须是可
   随机寻址的索引结构（KV 树），不能用 AOF 追加日志**（AOF 是顺序追加，随机读单行需
   扫描，懒加载退化）。即冷数据落盘形态 = VarBTree 快照（per-table KV），AOF 只承载
   增量写。
3. **列式按块懒加载**（col_mem）：列存天然按「列块/行组」组织，冷块整块 lazy load
   （读盘整块 + 块内解压），比行级更省 I/O；块级 TTL/LRU 淘汰，写回用块覆盖。

**可行性与取舍**：
- 可行。本质上把「内存引擎」从「整表常驻」改成「KV 缓存 + 磁盘 KV 权威存储」——和
  RocksDB / 大型缓存分级一致。但要注意：
  - **一致性**：热区回写冷区与 AOF 的交互（TTL 淘汰写回时机、崩溃时热区未回写部分以 AOF
    为准）；TTL 是「过期不活跃淘汰」，不能删数据（只是降级到冷区）。
  - **写路径**：新写入仍走 AOF + 入热区；冷区是快照式（重启时热区=空，冷区 KV 为权威底，
    AOF 增量重放重建热区）。
  - **启动加载**：只加载 schema + 冷区元信息（每表 KV 树根/页），不 load 行——启动秒级。
  - 复杂度高（★5），建议作为独立阶段而非塞进当前 P25。

**决策（2026-08-18 用户确认）**：先做「表级懒加载」（方案①），行级热冷分离列为后续独立阶段
**P27 分层存储**。表级懒加载已作为 **P25.2** 收尾落地（见下）。

### P25.2 表级懒加载（已完成，2026-08-18）

**目标**：row_mem / col_mem 启动只读「表目录 + schema」，行数据按表首次访问时才从磁盘加载——
多表大库启动秒级，只碰用到的表。

**实现**：
```text
engine/TableCatalog.java            # 权威 DDL 记录：表清单 + 最新 schema + maxLsn（table-catalog.bin）
engine/row/TableState.loaded        # volatile boolean：行数据是否已懒加载
engine/column/ColumnTable.loaded    # 同上
engine/row/Snapshot.java            # per-table 快照 snapshots/<table>.snap（保留多表 API 供测试）
engine/column/ColumnSnapshot.java   # per-table 列存快照 snapshots/<table>.csnap
engine/row/RowMemoryEngine          # restore 只读 catalog；loadTable 读快照 + 按 LSN 水位重放该表 AOF
engine/column/ColumnMemoryEngine    # 同 row_mem；重放进 delta 后 mergeDelta
```
- **存储形态**：`table-catalog.bin`（权威表清单 + 最新 schema + maxLsn，原子 rename 重写）+ per-table
  AOF `<table>.aof` + per-table 快照 `snapshots/<table>.snap|.csnap`。
- **懒加载**：`restore()` 只读 catalog，预置 `loaded=false` 的空表状态，`lsn.set(catalog.maxLsn)`；
  `schema()/tableNames()` 不触发加载；`rowCount/get/scan/DML` 经 `maybeLoaded/requireTable` 触发的
  `loadTable(name)`（synchronized）读取该表快照（watermark）+ 重放 `lsn > watermark` 的该表 AOF 记录。
- **checkpoint 只快照脏表**：`dirtyTables` 集合（本会话改动）∪ AOF 文件尺寸 > 0（跨会话残留）；
  BOTH 顺序 = forceAllAofs → saveCatalog（maxLsn 前移，≥ 快照水位，崩溃窗口不误剪）→ 快照脏表 →
  截断各自 AOF。SNAPSHOT 只快照脏表；AOF 只 force。
- **DDL**：DROP 先原子更新 catalog 再删文件；RENAME 直接写新表全量快照（旧 AOF 记录表名为旧表，
  懒加载过滤会漏，故改名不依赖 AOF）；ALTER 记录自含 oldSchema+ops，加载时经 LSN 水位防二次应用。
- **LSN/水位崩溃安全**：catalog.maxLsn 先于快照写入、close 时再固化，重启计数器 ≥ 任何快照水位。
- **验收**：RowLazyLoadTest 7 + ColumnLazyLoadTest 6（启动不加载、AOF-only 懒加载、快照+AOF tail、
  多表独立加载、checkpoint 只快照脏表并截断、snapshot 模式忽略 AOF、懒加载后继续写）。全套 632 绿。


## P26 完整约束 + 分区 + 事件调度（UNIQUE / FOREIGN KEY / 分区 / EVENT） `[x]` 已完成

**目标**：补齐表级完整性约束与高级对象——**UNIQUE 唯一约束**、**外键 FOREIGN KEY + REFERENCES**（含级联动作）、**分区表 PARTITION BY**、**事件调度器 CREATE EVENT**。
视图 / 自定义函数（UDF）已在 **P21 扩展 SQL 能力**中规划，非空约束（NOT NULL）已由 P7/P8 实现——本阶段只补充缺失项（用户 2026-08-18 提出）。

**前置**：P7（解析 UNIQUE / FOREIGN KEY / PARTITION / EVENT 语法）、P8（执行器：唯一性校验、外键级联动作在 DML 中执行、事件体执行）、P9（事务：外键校验与级联在同一事务内原子执行、回滚一致）、P22（DDL 完备化：ADD/DROP 约束）、P14（字符集：约束列 collation 感知比较）。

**核心知识点**：
- UNIQUE 约束：
  - 列级 / 表级 `UNIQUE [KEY] (col...)`；实现 = 隐式二级索引（复用 P6 `createIndex`）+ 插入 / 更新时唯一性校验（先探测索引再写）。
  - NULL 语义对齐 MySQL：UNIQUE 列允许多个 NULL（NULL 不相等于 NULL）。
  - `ALTER TABLE ... ADD/DROP UNIQUE`（配合 P22）。
- 外键 FOREIGN KEY：
  - `FOREIGN KEY (col) REFERENCES t2 (col2) [ON DELETE|UPDATE CASCADE|SET NULL|RESTRICT]`。
  - 引用完整性：插入 / 更新子表时校验父表存在；删除 / 更新父表时按动作处理子表（CASCADE 级联、SET NULL、RESTRICT 拒绝）。
  - 同一事务内原子执行（配合 P9）；自引用 / 级联深度上限（防递归环）。
  - 元数据存 system 库（`system_fks`：child/parent 表列 + 级联动作），DDL 重写沿用原子 rename。
- 分区表 PARTITION：
  - `CREATE TABLE t (...) PARTITION BY RANGE|LIST|HASH|KEY (col) PARTITIONS n`。
  - 路由：插入 / 查询按分区键定位到对应分区；每分区独立物理存储（每分区一个树 / 文件）。
  - 分区裁剪：WHERE 分区键等值 / 范围 → 只扫命中分区（对齐 P17 优化器接口；正确性优先，裁剪为优化）。
- 事件调度器 EVENT：
  - `CREATE EVENT evt ON SCHEDULE EVERY n [HOUR|DAY|WEEK] DO <stmt>`（对齐 MySQL 事件调度器）。
  - 后台调度线程：到期执行 SQL 体；`ALTER EVENT` / `DROP EVENT` / `SHOW EVENTS` 管理。
  - 单机版调度用 `ScheduledExecutorService`；事件定义持久化到 system 库，重启后继续。

**核心类**：

```text
sql/ast/
├── UniqueKeyDef.java               # UNIQUE 约束定义（列/表级）
├── ForeignKeyDef.java              # FOREIGN KEY + REFERENCES + 级联动作
├── PartitionDef.java               # PARTITION BY RANGE/LIST/HASH/KEY
└── EventStmt.java                  # CREATE/ALTER/DROP EVENT + 调度表达式
engine/constraint/
├── UniqueIndex.java                # UNIQUE → 隐式二级索引 + 唯一性校验
├── ForeignKeyManager.java          # 外键注册 + 引用完整性校验 + 级联动作
├── PartitionManager.java           # 分区路由 + 裁剪（ScanOp 之上加 PartitionFilter）
└── EventScheduler.java             # 事件调度线程 + 到期执行 + 定义持久化
```

**JDK 8 注意**：
- 唯一性校验用「先探测索引再写」，与事务 WAL 同序；并发唯一性冲突靠索引唯一性 + 校验重试。
- 外键级联在 DML 事务内执行（复用 P9 行锁 / 事务上下文）；禁止级联超过深度上限。
- 分区裁剪为 ScanOp 之上的过滤器；分区键比较 collation 感知（P14）。
- 事件调度用 `ScheduledExecutorService`，事件定义落 system 库（临时文件 + 原子 rename），重启重载。

**验收标准**：
- `CREATE TABLE t (id INT UNIQUE)`：重复插入被拒；`ALTER TABLE ADD/DROP UNIQUE` 生效；多 NULL 允许。
- 外键：子表插入引用不存在的父键被拒；`ON DELETE CASCADE` 删除父行级联删子行；`RESTRICT` 拒绝删除。
- 分区表：按分区键插入路由到正确分区；WHERE 分区键查询结果正确（裁剪为优化，正确性优先）。
- `CREATE EVENT evt ... DO INSERT ...`：到时间自动执行；`DROP EVENT` 停止；重启后事件定义仍在。
- 约束 / 分区 / 事件与事务（P9）、字符集（P14）正确协同。

**难度**：★★★★★

---

## P27 分层存储（热/冷分离：内存热区 + 磁盘冷区 + 惰性降级） `[x]` 已完成

**目标**：让内存引擎表在数据很大（1G / 10G）时**不一股脑常驻内存**——热数据在内存（带 TTL），
冷数据在磁盘懒加载。P25.2 已做「**表级**懒加载」（整表按需加载），P27 把粒度细化到**行/列块**
（内存热区 + 磁盘冷区），大表只把被访问的部分留在内存。

**来源**：用户 2026-08-18 提出——「如果内存引擎存磁盘的数据很大，比如 1G 10G 的启动加载的话，
会很慢……可不可以设置一部分热数据一部分冷数据，热数据加载在内存，热数据设置 TTL，冷数据还在
硬盘上懒加载」。用户确认：冷区磁盘存储 = **per-table KV 树（VarBTree）**；本阶段先做表级懒加载
（P25.2 已落地），行级热冷分离立项为 **P27**。

**前置**：P25.2（表级懒加载：TableCatalog + per-table 快照/AOF + 懒加载守卫）、P2.3（VarBTree
变长 KV 树 = 冷区存储）、P15/P16（列存块组织）、P14（排序规则）。

**架构**：

```text
内存引擎表 = 热区（内存，Row/块 缓存） + 冷区（磁盘，per-table VarBTree 快照） + AOF（增量写）
┌─────────────────────────────────────────────────────────────────┐
│ 热区 HotRegion（LinkedHashMap/ConcurrentHashMap，TTL 保鲜）        │
│   get → 命中直接返回；未命中 → 冷区读取 + 提升入热区（重置 TTL）       │
│   后台线程按 TTL 把不活跃行「降级」回冷区（写回，非删除）             │
├─────────────────────────────────────────────────────────────────┤
│ 冷区 ColdRegion（per-table VarBTree，key=pk、value=row/块字节）    │
│   权威持久底；随机寻址单行，懒加载的寻址基础（AOF 顺序追加不可随机读）│
├─────────────────────────────────────────────────────────────────┤
│ AOF（增量写，WAL-first）：新写入仍先 AOF 后入热区；崩溃恢复 = 冷区    │
│   KV 为权威底 + AOF 增量重放重建热区                                 │
└─────────────────────────────────────────────────────────────────┘
```

**核心知识点**：
- **热/冷区语义**：热区 = 最近被访问的行缓存（TTL 内访问重置保鲜）；冷区 = 全部行的磁盘权威副本。
  TTL 超期只把行**降级**到冷区（写回），**绝不删除数据**（区别于缓存淘汰丢数据）。
- **冷区必须可随机寻址**：行级懒加载需 O(log n) 点查，冷区用 per-table VarBTree（P2.3 已验证，
  key=pk、value=Row 编码），不能用 AOF 追加日志（顺序追加随机读要全扫）。
- **写路径**：INSERT/UPDATE/DELETE → AOF 追加（WAL-first）+ 更新热区（含 TTL 保鲜）+ 冷区后续
  惰性回写；冷区不回写也正确（AOF 重放可重建）。
- **崩溃恢复**：冷区 KV 为权威底（等同快照水位）+ AOF 增量重放（LSN 水位剪枝，复用 P25.2）；
  热区内容崩溃即失，重启从冷区按访问重建——**热区是缓存，冷区 + AOF 是真相**。
- **降级写回时机**：TTL 到期行写回冷区 KV；写回前若 AOF 已有更新则冷区暂时落后也一致
  （重启以 AOF 为准）。**逐出/降级前必须脏写回**（dirty-writeback-before-eviction）。
- **列存块级**（col_mem）：冷区按「列块/行组」整块存储，冷块懒加载 + 块级 TTL/LRU 淘汰，
  读盘整块、写回整块覆盖，比行级更省 I/O（P16 Base+Delta 思路复用）。
- **一致性**：热区写回冷区与 AOF 交互——降级写回是「缓存落盘」非「提交」，AOF/冷区水位
  保证任意崩溃点收敛（对齐 P25.2 checkpoint 水位语义）。
- **容量控制**：热区可设上限（max 行/块），超限 LRU 淘汰降级；配合 TTL 双保险。

**核心类（计划）**：
```text
engine/hotcold/
├── HotRegion.java        # 热区缓存：LinkedHashMap(accessOrder) + TTL 保鲜 + LRU 上限
├── ColdRegion.java       # 冷区：per-table VarBTree（pk → row/块字节），open/loadRow/storeRow/compact
├── TieredTableState.java # 引擎表状态：热区 + 冷区句柄 + TTL 配置 + loaded 语义（对齐 TableState）
├── TieredWriteback.java  # 后台降级任务：扫热区 TTL/LRU 超限行 → 脏写回冷区
└── RowMemoryEngine/ColumnMemoryEngine  # 接入热/冷区：get/scan 命中热区，miss 冷区提升
```
（形态待 P27 实现时细化；不新建引擎名，改造 row_mem/col_mem 或新增 `row_tier` 待定。）

**实现要点**：
- 配置：`hot.max.rows`（热区行数上限）/ `hot.ttl.seconds`（TTL）/ `hot.interval.seconds`（降级扫描间隔）。
- get 路径：`hot.get(pk)` 命中返回；miss → `cold.loadRow(pk)` + 提升入热区（重置 TTL）。
- scan 路径：冷区全扫成本高 → 先按冷区 VarBTree 范围扫描物化 + 合并热区（覆盖/新增）——
  对齐 P25.2 懒加载的「快照 + delta 合并」语义（冷区=快照、热区=delta）。
- 写路径：AOF 先落（WAL-first）→ 热区更新（TTL 保鲜）；热区写回冷区由降级任务/checkpoint 触发。
- checkpoint：冷区 KV 全量写回（对齐快照水位）+ AOF 截断；崩溃恢复 = 冷区 + AOF 重放。
- 惰性降级：TTL 超期 or 热区超上限 → `dirty-writeback-before-eviction` 后移出热区。

**验收标准**：
- 大表写入后启动：启动只读 schema + 冷区元信息（不 load 行），秒级。
- 首次访问某行：从冷区读取并提升入热区；重复访问命中热区（无盘读）；TTL 超期后不再命中（降级回冷区）。
- 降级后数据仍在：降级 ≠ 删除，重启后冷区 + AOF 恢复全部行。
- 写路径：写后热区可见、重启后数据一致（AOF 权威）；崩溃任意点收敛。
- 热区 LRU 上限：超限淘汰并脏写回，数据不丢。
- 列存（col_mem）：块级懒加载 + 分析查询正确。
- 全套测试全绿（含 TTL/LRU/降级/崩溃收敛用例）。

**难度**：★★★★★

---

## P28 多库扩展 + information_schema（配置元数据 SQL 可查）

**目标**：从单库模型扩展为**多数据库（multi-database）**——`CREATE/DROP DATABASE`、`USE db`、`db.table` 限定名，每个库独立数据目录与元数据；并落地 **information_schema 系统库**，把**认证（用户/登录/网络权限）、授权（角色/权限/RLS/掩码）、系统配置（全局变量/服务设置/网络权限）、库表对象（库/表/列/引擎/序列/事件/分区/索引/约束）、错误码**等**全部配置元数据做成 SQL 可查的系统视图**（对齐 MySQL information_schema + SHOW VARIABLES 语义）。元数据与各 `*.bin` 权威文件及 `Config` **同源**（查询时直读或缓存 + 失效刷新），不额外维护一套配置——**配置信息统一走 information_schema 对外暴露**。

**来源**：用户 2026-08-20 提出——「需要扩展多库，以及配置信息走类似 MySQL information_schema」；并强调**认证、授权、网络、系统配置等都要走 information_schema**：相关的表、库、字段、用户权限等都要可查询。多库是**分库分表（P18/P19）的前置**：分片按库路由需要库级命名空间与库级元数据。

**引擎模式约束（随多库正式化为「库级属性」，P24 已有单库语义）**：
- **行式库**（DbManager ROW 模式）里建**列式表** → 报错（"engine 'x' not available in y mode"）；
- **列式库**（COLUMN 模式）里建**行式表** → 同样报错；
- **mix 库**两种引擎的表都可建（MixStorageEngine 按表路由）。
- P28 把该约束提升为每个库自带 `mode`/默认引擎属性，跨模式建表在库级拒绝。

**前置**：P24（DbManager 模式分派 + MixStorageEngine 按表路由）、P25.2（TableCatalog 目录形态）、P13（auth.bin 用户/角色/权限）、P23（sequences.bin）、P26（events.bin/分区/约束）、P29（error_codes 视图）、P10（网络层：连接 host 用于网络权限匹配）。

**核心知识点**：
- **多库模型**：
  - `CREATE DATABASE [IF NOT EXISTS] dbname [DEFAULT ENGINE=...] [DB_MODE row|column|mix]` / `DROP DATABASE [IF EXISTS] dbname` / `USE dbname` / `SHOW DATABASES`。
  - SQL 名称解析：`db.table`（及 `db.table.col`）限定名 → 跨库查询（省略库名 = 当前库）；`DATABASE()` 当前库函数。
  - 存储布局：`dbPath/<dbname>/` 子目录 = 一个库，库内 catalog/auth/sequences/events 各自独立（复用 P25.2 目录形态）；根目录存库目录文件 `databases.bin`（库清单 + 各库 mode/默认引擎）。
  - 引擎模式约束按库生效（见上）；无 `USE` 时默认库（启动 `--db`/首个建库）或显式限定名。
- **网络权限（新增 host 级访问控制，对齐 MySQL `'user'@'host'`）**：
  - 账号升级为 `'user'@'host'`：`CREATE USER 'alice'@'localhost' [PASSWORD 'x']`，host 支持 `%`（任意）、`192.168.%`（前缀）、具体 IP/域名。
  - 连接认证 = 用户名 + 来源 host **双重匹配**：网络层 `Session` 取对端地址，未命中任何 `@host` 规则 → 拒绝连接。
  - 存储：host 规则并入 `auth.bin`（用户段带 host 字段）；`information_schema.user_hosts / network_permissions` 可查。
  - 既有 `'user'`（无 host）兼容为 `'user'@'%'`。
- **information_schema 系统视图（只读虚拟表，Executor 内建路由拦截 `information_schema.*`，按域完整目录）**：
  - **库/表/字段（对象域）**：`databases` / `schemata`、`tables`（库/表名/引擎/行数/持久化模式）、`columns`（列名/类型/长度/可空/默认/自增/排序规则/掩码）、`engines`、`sequences`、`events`、`partitions`、`indexes` / `statistics`、`table_constraints`（P26 UNIQUE/FK）。
  - **认证域**：`users`（user_name/host/password_hash/salt/created/status）、`sessions`（活跃登录会话：user/host/connect_time/last_activity，可选）、`user_hosts`（host 白名单规则）。
  - **授权域**：`roles`、`role_grants`（角色→用户/角色）、`privileges`（对象粒度 GLOBAL/TABLE/COLUMN × 动作 SELECT/INSERT/UPDATE/DELETE）、`rls_policies`、`masks`。
  - **系统配置/网络域**：`system_config` / `global_variables`（`persistence.mode`、`db.mode.default.engine`、`hot.*`、默认字符集/排序规则、max_rows 等 **Config 键值**）、`server_settings`（bind host/port/dbPath/引擎）、`network_permissions`。
  - **错误码域**：`error_codes`（P29 提供）。
  - JDBC `DatabaseMetaData.getTables/getColumns/getCatalogs/getSchemas/getIndexInfo` 改为走信息模式。
- **SHOW 语句别名**：`SHOW DATABASES / TABLES / COLUMNS / USERS / GRANTS / VARIABLES` 等 = information_schema 视图的语法糖（方便 CLI/运维，可选）。
- **权限可见性**：information_schema 只暴露当前用户有权限可见的对象（对齐 MySQL——非全局权限用户看不到他人库表）；`GRANT` 粒度扩展支持 `db.*`、`db.table`、`db.table(col)` + `@host`。

**核心类（计划）**：
```text
catalog/
├── Database.java          # 库元数据：name/mode/defaultEngine
├── DatabaseCatalog.java   # 库目录（databases.bin）+ USE / 限定名解析 + 建删库
auth/
├── User.java              # + host 字段（'user'@'host'）
├── NetworkPermission.java # host 白名单匹配（% / 前缀 / 精确 / CIDR）
└── UserManager.java       # 建用户带 @host；认证按 (user, host) 双重匹配
infoschema/
├── InfoSchema.java        # 内建系统库：Executor 路由拦截 information_schema.*
├── InfoSchemaObjects.java # DATABASES/TABLES/COLUMNS/ENGINES/SEQUENCES/EVENTS/PARTITIONS/INDEXES/CONSTRAINTS
├── InfoSchemaAuth.java    # USERS/SESSIONS/USER_HOSTS/ROLES/ROLE_GRANTS/PRIVILEGES/POLICIES/MASKS（读 auth.bin）
└── InfoSchemaSystem.java  # SYSTEM_CONFIG/GLOBAL_VARIABLES/SERVER_SETTINGS/NETWORK_PERMISSIONS（聚合 Config + 网络配置）
sql/
├── DatabaseStmt.java      # CREATE/DROP DATABASE / USE / SHOW DATABASES AST + 解析
├── Qualifier.java         # db.table(.col) 名称解析
└── ShowStmt.java          # SHOW DATABASES/TABLES/COLUMNS/USERS/GRANTS/VARIABLES 别名
```

**JDK 8 注意**：
- `databases.bin` 用临时文件 + 原子 rename（对齐 catalog.bin/table-catalog.bin）。
- information_schema 虚拟表实现现有 `Scan/Filter` 接口、复用 Volcano 算子，不做物化存储；`system_config` 直接聚合 `Config`（Map 快照）无 IO。
- 跨库锁粒度：按 `db:table` 复合键（复用 P9 LockManager 键拼接约定）。
- 网络权限 host 匹配：`Session` 保存 `InetSocketAddress.getHostString()`（网络层连接时取），匹配规则 `%` / 前缀 / CIDR / 精确。
- `DatabaseMetaData.getCatalogs/getSchemas` 接入库清单。

**验收标准**：
- **多库**：`CREATE DATABASE a/b` → `USE a` 建表 → `SELECT * FROM b.t` 跨库可查 → `DROP DATABASE` 删数据目录与元数据；行式库建列式表报错、列式库建行式表报错、mix 库两者可建（模式约束多库各自生效）。
- **网络权限**：`CREATE USER 'alice'@'localhost'` 后匹配 host 可登录、不匹配 host 被拒；`information_schema.user_hosts / network_permissions` 反映规则。
- **信息模式全覆盖**：对象域（databases/tables/columns/engines/sequences/events/partitions/indexes/constraints）、认证域（users/sessions/user_hosts）、授权域（roles/role_grants/privileges/rls_policies/masks）、系统配置域（system_config/global_variables/server_settings/network_permissions）**全部可 `SELECT` 且与真实状态一致**；`users/privileges` 反映 auth.bin；无权限用户看不到他人库表。
- JDBC getTables/getColumns/getCatalogs/getSchemas 走信息模式结果正确。
- `GRANT SELECT ON a.t` 多库粒度 + `@host` 生效；分库分表（P18）按库路由的前提成立。
- 全套测试全绿（多库建删/跨库查询/模式约束/网络权限匹配/全域信息模式视图/权限隔离）。

**难度**：★★★★★（多库 + 全域信息模式 + 网络权限，工作量大）

---

## P29 错误码体系（ErrorCode 常量表 + 英文描述）

**目标**：建立 **diatom-db 自维护的错误码体系**——集中定义数值错误码（**自研编号**，不复刻 MySQL 编号）与**英文错误描述**，把「错误码 + SQLSTATE + 描述」**维护成一张可查询的表**（`information_schema.error_codes`，数据与代码同源），并让所有错误出口（`SqlExecException`/`SqlParseException` → 网络 ERROR 包 → JDBC `SQLException` → Web API）携带**一致的错误码**，供程序化识别。

**来源**：用户 2026-08-20 提出——「错误码常量表也需要，diatom-db 维护自己的错误码，把错误码和错误码描述都维护到表里，描述使用英文」。

**前置**：P7（解析错误带行列号）、P8（执行错误）、P13（权限/认证错误）、P28（information_schema 承载 error_codes 表）。

**核心知识点**：
- **`ErrorCode` 枚举（唯一事实源，code + SQLSTATE + 英文模板）**，分类段：
  - `1000` 解析类（`PARSE_ERROR`）、`2000` 执行类（缺表/缺列/类型）、`3000` 权限/认证类、`4000` 事务/锁类、`5000` 存储/IO 类、`6000` 协议/通信类。
  - 示例：`PARSE_ERROR(1001, "42000", "Syntax error")`、`TABLE_NOT_FOUND(2001, "42S02", "Table 'x' doesn't exist")`、`AUTHENTICATION_REQUIRED(3002, "28000", "Authentication required")`、`INVALID_USER_OR_PASSWORD(3003, "28000", "Invalid user or password")`、`PERMISSION_DENIED(3001, "42000", "Permission denied")`、`LOCK_TIMEOUT(4001, "40001", "Lock wait timeout exceeded")`。
- **枚举 → `error_codes` 表**：构建期/启动期从枚举生成行（`code / sqlstate / description(英文) / category`），Executor 路由 `information_schema.error_codes` 查询；**代码与表同源**，新增错误码只需改枚举。
- **异常携带错误码**：`SqlExecException`/`SqlParseException` 增 `ErrorCode` 字段（默认分类通用码）；**消息保持现有人类可读文本，错误码用于程序化识别**。
- **出口同步（协议升级 + 兼容）**：
  - 网络 ERROR 包 `[line][col][msg]` → 追加 `[int code]`；老客户端缺省视为 0/通用码。
  - JDBC：`SQLException.setErrorCode(code)` + SQLSTATE 用枚举 SQLSTATE（替代现在写死的 HY000/08S01/0A000）。
  - Web API：响应体 `{ok:false, code:3001, error:"..."}`；Shell/CLI 文本渲染追加 `[code]`。
- **错误码文档**：`docs/error-codes.md`（枚举扫描生成，作为对外契约）。

**核心类（计划）**：
```text
type/errorcode/
├── ErrorCode.java          # 枚举：code + sqlstate + 英文 description（唯一事实源）
├── ErrorCodes.java         # 查表/分类工具（byCode / bySqlstate）
└── ErrorCodeTable.java     # 枚举 → information_schema.error_codes 行工厂
exec/SqlExecException.java  # + ErrorCode 字段（默认 EXEC_ERROR）
sql/SqlParseException.java  # + ErrorCode 字段（默认 PARSE_ERROR）
net/protocol/ResultPacket.java # ERROR kind 增 code 字段（协议版本协商兼容）
jdbc/EmbeddedBackend/RemoteBackend # SQLException.setErrorCode + SQLSTATE 映射
web/…                       # 响应体增 code
```

**JDK 8 注意**：
- error_codes 行即时从枚举生成，无持久化文件、无 IO。
- 协议 ERROR 包格式变更用版本号/可选项兼容（旧客户端不读 code 不受影响）。
- SQLSTATE 用标准 5 字符（对齐 JDBC `getSQLState()` 约定）。

**验收标准**：
- `SELECT * FROM information_schema.error_codes` 返回全部枚举（code/sqlstate/英文 description），与代码一致。
- 典型错误（语法错误/缺表/权限拒绝/认证必需/锁超时/通信失败）在各出口返回**一致的 code**：嵌入式 `SqlExecException.getErrorCode()`、JDBC `SQLException.getErrorCode()/getSQLState()`、Web 响应 `code`、网络 ERROR 包 code。
- 新增一个错误码 = 只加枚举 + 文档重新生成，各出口自动同步。
- 全套测试全绿（ErrorCodeTest + 各出口错误码断言）。

**难度**：★★★☆

---

## P30 嵌入式采集同步「快吞慢吐」（edge-sync-design.md 落地）`[x]` 已完成

**目标**：落地 `edge-sync-design.md` 描述的「**嵌入式采集终端落库 + 批量同步**」——采集终端内嵌 diatom-db 快速落库（**快吞**），经 SyncEngine 读 **binlog 提交后变更流**、按批推送中心 OLTP/BI 库（**慢吐**）。按设计稿 MVP 分期交付：**M1 全量迁移工具 → M2 binlog 增量同步器 → M3 清洗作业框架**；一致性模型 at-least-once + 目标端幂等键去重，水位断点续传。

**来源**：设计稿 `edge-sync-design.md`（2026-08-19，讨论稿未写代码）；用户 2026-08-20 确认纳入计划。

**前置**：P20（binlog 提交后变更流：每条带 LSN/提交时间戳/表名/主键/变更后行镜像）、P10（网络）、P11（JDBC 驱动 = 目标端批量投递通道）、P26（分区：raw 表按天 RANGE 分区）、P25/P25.2（持久化模式 + 表级懒加载）、P28（多库：中心端多库目标）。

**核心知识点**：
- **快吞**：采集 SQL → Executor → WAL/AOF 落盘（WAL-first 崩溃安全）；**周期性 fsync**（每 1s 或每 N 条 force，配置暴露）保吞吐；raw 表 append-only、无 UNIQUE/FK 约束（P26 约束全扫是瓶颈）、**按天 RANGE 分区**（旧分区直接 drop）。
- **慢吐**：`SyncEngine` 读 binlog ≥ `lastSyncedLsn` → 按表/批构造目标端 DML → 目标端 JDBC batch 提交 → 提交成功后推进水位。
- **一致性：at-least-once + 目标端幂等键**：中心表带 `source_id`，主键=(source_id, 业务键)，upsert 去重；BI 列式 append + 幂等键去重。**先目标提交后推水位**，崩溃窗口重推由幂等吸收（不做 exactly-once/分布式事务）。
- **目标两类语义**：中心 OLTP（MySQL/PG）= upsert + delete（JDBC batch/多行 INSERT）；BI 列式（ClickHouse）= append + 幂等键（写入队列），分开实现。
- **清洗**：形态 A 转换表（`INSERT INTO cleaned SELECT ... FROM raw`，推荐）/ 形态 B 原地 UPDATE；推 raw 或 cleaned 由目标表决定（同一 binlog 两段）；增量清洗读新增 binlog 段（M3）。
- **多目标隔离**：每目标独立水位、独立段消费；重试指数退避、失败批不丢（水位不推进）、可人工介入。
- **类型映射**：diatom-db INT/BIGINT/FLOAT/DOUBLE/VARCHAR/VARBINARY → MySQL/PG/ClickHouse（edge-sync-design §7 表）；时间字段 diatom-db 侧存 VARCHAR，推送时清洗层规整为目标时间类型。
- **binlog 约束（回写 P20）**：变更记录必须带**主键 + 变更后行镜像**，否则 SyncEngine 无法构造目标端 DML。

**核心类（计划）**：
```text
sync/
├── SyncEngine.java          # 主循环：读 binlog 段 → 构造目标 DML → 批提交 → 推水位
├── ChangeReader.java        # 按 LSN 段读 binlog（复用 WalReader/Binlog 段）
├── TargetWriter.java        # JDBC 目标抽象（upsert / append 两类实现）
├── SyncWatermark.java       # lastSyncedLsn 持久化（每目标一份，原子重写）
├── SyncRetry.java           # 指数退避 + 失败批留存
└── FullMigrator.java        # M1 全量迁移：分批读 + 类型映射 + 目标 batch
etl/
└── CleanJob.java            # M3 清洗作业框架（批量/增量触发）
```

**JDK 8 注意**：
- 变更流批处理用 `LinkedBlockingQueue` + 单线程消费者（同 pk 保序），幂等键用 `ConcurrentHashMap` 去重。
- 目标端批提交用 `PreparedStatement.addBatch/executeBatch`（MySQL `rewriteBatchedStatements`）；PG COPY 为 M3 优化。
- 水位文件临时文件 + 原子 rename（对齐其它 `*.bin`）。

**验收标准**（edge-sync-design MVP 分期）：
- **M1**：diatom-db 全量迁移到任意 JDBC 目标（分批读/类型映射/目标 batch），断点可续。
- **M2**：P20 binlog 就绪后，增量变更按水位推送：中心 OLTP upsert 去重、BI 列式 append 幂等键；终端重启从水位续传；目标端重推幂等不产生脏数据。
- **M3**：清洗作业框架 + 多目标隔离 + PG COPY/MySQL 优化 + schema 演进（加列检测/告警）。
- 快吞吞吐基准：周期性 fsync 下 WAL/AOF 写入不成为瓶颈（raw 表去约束）。
- 全套测试全绿（FullMigratorTest / SyncEngineTest / WatermarkTest / 崩溃续传）。

**难度**：★★★★☆（M1 简单，M2 依赖 P20 binlog，M3 工程化）

---

## P31 SQL99 窗口函数 + 递归查询 + 常用函数扩展（以 MySQL 为基）

**目标**：补齐分析型 SQL 能力——**SQL99 窗口函数**（`OVER` 分区/排序/帧）、**递归查询**（`WITH RECURSIVE` CTE 到不动点）、**常用 SQL 函数补全**（字符串/数值/日期时间，**以 MySQL 函数集为基准扩展**，当前无原生时间类型，时间以 VARCHAR+函数解析折衷，对齐 edge-sync-design §7 规整约定）。

**来源**：用户 2026-08-20 提出——「P31 需求是要支持 SQL99 窗口函数和递归查询，以及补充一些常用的 SQL 函数，可以以 MySQL 为基础扩展」。

**前置**：P8（执行器算子管线 + 表达式求值）、P17（CBO/Planner：窗口/CTE 进计划不破坏语义）、P14（排序规则：窗口 ORDER BY 列 collation）。

**核心知识点**：
- **窗口函数（SQL99）**：
  - 语法：`func() OVER ([PARTITION BY col,...] [ORDER BY col [ASC|DESC],...] [frame])`。
  - 三类窗口函数：
    - **排名类**：`ROW_NUMBER / RANK / DENSE_RANK / PERCENT_RANK / CUME_DIST / NTILE(n)`；
    - **聚合类作窗口**：`SUM / AVG / COUNT / MIN / MAX` 带 `OVER`（含帧聚合）；
    - **取值类**：`LAG(col,n,def) / LEAD(col,n,def) / FIRST_VALUE / LAST_VALUE / NTH_VALUE`。
  - **帧（frame）**：`ROWS BETWEEN UNBOUNDED|n PRECEDING|CURRENT ROW|n FOLLOWING|UNBOUNDED FOLLOWING AND ...` 与 `RANGE`；**默认帧**（无 ORDER BY = 整分区；有 ORDER BY = 到当前行）。
  - **执行模型**：新 `WindowOp` 算子（Volcano 扩展：分区 → 区内排序 → 帧求值），`OVER` 表达式在投影阶段识别展开；**窗口函数禁止出现在 WHERE/GROUP BY**（SQL99，仅 SELECT/ORDER BY）。
- **递归查询（WITH RECURSIVE）**：
  - `WITH RECURSIVE cte(cols) AS (anchor SELECT UNION [ALL] recursive SELECT) SELECT ...`；非递归 `WITH cte AS (...)` 简单 CTE 一并支持（内联子查询复用）。
  - **执行**：锚点集 → 迭代到不动点；`UNION` 去重 / `UNION ALL` 不去重；**深度/总行数上限保护**防死循环（超出报错）。
  - 常见用例：1..n 累加、组织架构树、斐波那契、依赖闭包。
- **常用函数扩展（以 MySQL 为基）**：
  - **字符串**：`LENGTH / CHAR_LENGTH / CONCAT / CONCAT_WS / SUBSTRING / LOWER / UPPER / TRIM / LPAD / RPAD / REPLACE / REVERSE / REPEAT / LOCATE / LEFT / RIGHT / ASCII / CHAR`。
  - **数值**：`ABS / CEIL / FLOOR / ROUND / TRUNCATE / MOD / POWER / SQRT / RAND / RAND(n) / SIGN / GREATEST / LEAST`。
  - **日期时间（VARCHAR 时间折衷）**：`NOW / CURDATE / CURTIME / DATE_FORMAT / YEAR / MONTH / DAY / HOUR / MINUTE / SECOND / DATEDIFF / DATE_ADD / STR_TO_DATE`——时间字段存 ISO 字符串，函数侧解析/格式化，跨库推目标时清洗层规整为真实时间类型。
  - **逻辑/流程**：`IF / IFNULL / NULLIF / COALESCE`（CASE 已有）；**聚合扩展**：`GROUP_CONCAT`（可选 `JSON_*`）。
  - **注册表化**：把 `Functions` 内建函数表重构为 `FunctionRegistry`（名称大小写不敏感 → 实现），为 P21 UDF 打地基。
- **与 P21 边界**：P31 只做**内建**函数 + 窗口/递归；P21 仍负责方言层 + UDF + 视图 + 存储过程 + 触发器。

**核心类（计划）**：
```text
exec/operator/WindowOp.java       # 窗口算子：分区 → 区内排序 → 帧求值（Volcano）
exec/window/
├── WindowFrame.java              # ROWS/RANGE 帧边界求值（含默认帧）
└── WindowFunctions.java          # 排名/聚合/取值三类窗口函数实现
exec/cte/
├── RecursiveCteOp.java           # WITH RECURSIVE 迭代算子（锚点 + 不动点 + 深度/行数上限）
└── CteRegistry.java              # CTE 名 → 子查询，外层语句复用
sql/ast/
├── WindowSpec.java               # OVER (PARTITION BY/ORDER BY/frame) AST
├── WindowCallExpr.java           # func OVER (...)
└── WithStmt.java                 # WITH [RECURSIVE] cte AS (...) SELECT ...
sql/Parser.java                   # OVER 子句 + WITH RECURSIVE 解析
exec/FunctionRegistry.java        # 内建函数注册表（Functions 重构）+ 新增函数
```

**JDK 8 注意**：
- 窗口分区物化为数组后帧求值（分区通常可控），避免每行重扫分区。
- 递归迭代用显式栈/队列 + `HashSet` 去重（UNION），深度/行数上限防失控（JDK8 无 java.util.stream 依赖，手写迭代）。
- 函数注册表用 `static Map<String, FunctionImpl>`（名称 `toUpperCase(Locale.ROOT)` 查找）。
- 日期函数操作 VARCHAR，解析失败抛明确错误（对齐 P14 STRICT 编解码风格）。

**验收标准**：
- 排名/聚合/取值窗口函数结果与 MySQL 一致（含分区、区内排序、`ROWS/RANGE` 帧、默认帧）；窗口函数出现在 WHERE/GROUP BY 报错。
- `WITH RECURSIVE`：1..n 累加 / 组织树 / 斐波那契正确；`UNION` vs `UNION ALL` 去重语义正确；非递归 CTE 可用；死循环被深度上限截断并报错。
- 新增常用函数（字符串/数值/日期）结果正确；`NOW / DATE_FORMAT / STR_TO_DATE` 在 VARCHAR 时间上工作。
- 窗口 + 聚合 + `ORDER BY` 组合正确；CBO 下窗口/CTE 结果不因计划变化而改变。
- 全套测试全绿（ParserWindowTest / ExecutorWindowTest / RecursiveCteTest / FunctionRegistryTest）。

**难度**：★★★★☆（窗口帧与递归收敛是难点）

---

## P32 Hibernate 方言 + 单 jar 工程 `[x]` 已完成

**目标**：两条主线——① 提供 **Hibernate Dialect（`DiatomDialect`）**，让 ORM（Hibernate）经 JDBC 直连 diatom-db：JDBC 类型映射、自增/序列主键生成策略、分页方言、元数据适配（对齐 Hibernate `Dialect` SPI）；② **全模块合一单 jar 工程**：把 protocol + core + jdbc 合并为一个 fat jar（含 DiatomDriver + DiatomDialect + 引擎 SPI），应用 classpath 只加一个 jar 即可被 Hibernate 使用。

**来源**：用户 2026-08-24 提出——「P32 Hibernate 方言 + 单 jar 工程（Hibernate Dialect 让 ORM 直连；全模块合一 fat jar）」，2026-08-24 实现完成（hibernate-core provided；`jdbc/dialect/DiatomDialect` + `DiatomDialectResolver` + `DiatomServiceContributor` + META-INF/services 注册 + antrun 复制 `diatom-all.jar`）。

**前置**：P11（JDBC 驱动：Hibernate 走 JDBC `java.sql`）、P23（序列/自增主键：IDENTITY/SEQUENCE 生成器映射）、P22（完整 DDL：hbm2ddl 建表/改表）、P14（字符集/排序规则）、P28（多库：Hibernate catalog/schema 解析）、P8（执行器）。

**核心知识点**：
- **Hibernate Dialect 实现 `org.hibernate.dialect.Dialect`**：
  - 注册数据库标识：`getVersion()`/`getHibernateDialectName()`、JDBC driver 名、URL 前缀（`jdbc:diatom:`）。
  - 类型映射：`registerColumnType(int jdbcCode, String columnType)`——把 diatom-db 列类型（INT/BIGINT/FLOAT/DOUBLE/VARCHAR/VARBINARY，P7/P14）映射到 Hibernate 期望的 JDBC 类型码；列默认长度/可空走 P14 列定义。
  - 方言开关：`supportsSequences`、`supportsIdentityColumns`、`supportsLimit`、`supportsInsertReturningGeneratedKeys` 等按实际能力开关。
  - 主键生成：自增列（P23 `AUTO_INCREMENT`）→ `GenerationType.IDENTITY`，`getIdentitySelectString()` = `SELECT LAST_INSERT_ID()`；显式 `SEQUENCE`（P23 `NEXT VALUE FOR`）→ `GenerationType.SEQUENCE`，`getSequenceNextValString(seq)` = `NEXT VALUE FOR <seq>`。
  - 分页方言：Hibernate 默认 LIMIT 分页改写为 diatom-db 定制分页（P7 `PAGE n SIZE m`，非 LIMIT）——`getLimitString` 变换 SQL；或走 JDBC `Statement.setMaxRows` 兼容（P11 ResultSet 已支持）。
  - 元数据：Hibernate 建表/校验走 JDBC `DatabaseMetaData`（P11 `getTables/getColumns/getPrimaryKeys` 已有）；P28 完成后可切 information_schema 视图。
- **注册方式**：`hibernate.cfg.xml` / `persistence.xml` 设 `hibernate.dialect=com.github.obhen233.hibernate.DiatomDialect`；Hibernate 5.4/5.6（JDK8 兼容线）构造器接收 `DatabaseVersion`。
- **单 jar 工程（全模块合一）**：
  - 目标产物：`diatom-all.jar`（协议 + core + jdbc + 方言 + 引擎 SPI 合并），应用 + Hibernate-core 即可跑通，无需分别引三个模块。
  - 构建：maven-shade 多执行（**复用 P11 thin/全量双 jar 踩坑**——每执行唯一 id、同 id `phase=none` 禁掉基础执行防叠打、`maven-jar-plugin` `forceCreation` 防陈旧 artifact、`ServicesResourceTransformer` 合并 `META-INF/services`（JDBC 驱动/方言/引擎 Provider）+ 剔除签名文件）。
  - 与现有产物关系：`diatom-jdbc.jar`（全量，已含 core）已近似；P32 在其上加 `DiatomDialect` + 方言 ServiceLoader 注册 + 单 jar 冒烟验证（Hibernate 直连嵌入式/远程库建表 CRUD）。

**核心类（计划）**：
```text
jdbc/dialect/DiatomDialect.java   # extends Dialect：类型映射 + IDENTITY/SEQUENCE + 分页改写 + 元数据适配
jdbc/dialect/DiatomDialectResolver.java # Hibernate DialectResolutionInfo → DiatomDialect
META-INF/services/...             # 方言 + JDBC 驱动 ServiceLoader 注册（单 jar 内合并）
```

**JDK 8 注意**：
- Hibernate 版本：JDK8 用 **Hibernate 5.4/5.6**（`org.hibernate.dialect.Dialect` 稳定包路径）；Hibernate 6.x 改新 Dialect API，须先验证兼容再升级。
- 方言类只依赖 hibernate-core（随应用提供），不引 diatom 内部模块——保证单 jar 无循环依赖。
- 单 jar 的 `META-INF/services` 合并须 `ServicesResourceTransformer`（P10 已用），并剔 `META-INF/*.SF/.DSA/.RSA`。

**验收标准**：
- Hibernate 直连 diatom 嵌入式/远程库：hbm2ddl 建表、`save/update/delete`、HQL/Criteria 查询往返正确。
- `IDENTITY`（自增列）与 `SEQUENCE`（显式序列）两种主键生成策略在 diatom 上正确取回生成键；分页查询结果正确。
- 单 jar 产物：应用只依赖 `diatom-all.jar`（+ hibernate-core + hibernate 关联依赖）即可运行，无缺类/缺服务。
- 全套测试全绿（DiatomDialectTest / HibernateSmokeTest）。

**难度**：★★★☆☆（Hibernate 集成 API 面广但模式固定；单 jar 构建复用 P11 经验）

---

## P33 核心引擎 SPI（EngineProvider / EngineCapability）`[x]` 已完成

**目标**：把「引擎接入点」从 `EngineRegistry`（P4 内部机制）升级为**一等公民 SPI**——**当前六大引擎（row_mem / row_disk / row_mvcc / col_mem / col_disk / mix）作为内置参考实现**（类比 MySQL InnoDB/MyISAM），用户可**按 SPI 自实现引擎**注册接入；**`CREATE TABLE ... ENGINE=xxx` 与 `CREATE DATABASE ... DEFAULT ENGINE=xxx` DDL 统一走 SPI 解析**。**时序数据库引擎为后续任务**（本次只做 SPI 抽取，不实现时序引擎；后续任务已兑现为 P34）。

**来源**：用户 2026-08-24 提出——「P33 抽取出核心引擎接口 SPI（当前六大引擎作为基础实现，类比 MySQL InnoDB/MyISAM，用户可自实现；后续时序数据库引擎为后续任务），CREATE TABLE / CREATE DATABASE DDL 可指定引擎」，2026-08-24 实现完成（`engine/spi/EngineProvider` + `EngineCapability`（EnumSet<Capability> 含 APPEND_ONLY/RETENTION_POLICY 预留位）+ EngineRegistry 接入 + `engine/spi/example/HashMemProvider` 最小示例引擎，ServiceLoader 自动发现）。

**前置**：P4（`StorageEngine` 接口）、P24（`MixStorageEngine` 按表路由 + `EngineRegistry` 静态/ServiceLoader/运行时注册）、P28（`CREATE DATABASE DEFAULT ENGINE` 库级默认引擎）、P25（持久化模式）、P22（完整 DDL）、P17（`EngineCapability` 已存在的基础版）。

**核心知识点**：
- **现状基础**：`EngineRegistry`（P4 静态注册 + ServiceLoader SPI + 运行时 register）已具备按名建引擎；`StorageEngine.createTable(Schema, String engineName)`（P24）已支持按表指定引擎；`EngineCapability.of(engine)`（P17）已有 hasIndex/rowCount 适配。P33 把这些形式化为**稳定 SPI + 能力声明矩阵**。
- **SPI 三件套**：
  - `engine/spi/EngineProvider`：`String engineName()` + `EngineCapability capability()` + `StorageEngine create()`；第三方引擎实现此类即被注册中心接纳。
  - `engine/spi/EngineCapability`：能力声明（行式/列式、内存/磁盘、事务 MVCC、binlog、持久化模式、索引、分区、约束），供 CBO（P17）、`information_schema.engines`、DDL 校验按能力匹配；用 `EnumSet<Capability>` 避免布尔字段膨胀。
  - `EngineRegistry` 重构为 SPI 注册中心：内置六大引擎经 `META-INF/services/...EngineProvider` 注册（保留静态预注册兼容），第三方 jar 入 classpath 即被 ServiceLoader 扫描。
- **DDL 统一解析**：
  - `CREATE TABLE ... ENGINE=xxx`：解析器已有（P24），改为查 SPI 注册表 + 能力校验——未注册引擎报 `unknown or unsupported engine: ...`；能力不匹配（如对声明无 binlog 的引擎执行 BACKUP/PURGE BINLOG）在 DDL/语句层明确报错。
  - `CREATE DATABASE dbname DEFAULT ENGINE=xxx`：库级默认引擎（P28 已有语义）也走 SPI；`USE db` 后无 `ENGINE=` 的建表用库默认引擎。
  - `SHOW ENGINES` / `information_schema.engines`：列 SPI 注册的全部引擎 + 能力矩阵（对齐 MySQL `SHOW ENGINES`）。
- **六大引擎作基础实现**：row_mem/row_disk/row_mvcc/col_mem/col_disk/mix 全部迁移到 Provider 注册（内部 Provider 类），**行为不变**（不回归现有测试）。
- **时序引擎（后续任务，本次不做 → 已兑现为 P34）**：tsdb 引擎 = SPI 第一个外部示例——追加写优化（时间序索引）、保留策略、降采样；P33 收尾时在 `EngineCapability` 预留扩展位（`appendOnly`/`retentionPolicy`），届时 `CREATE TABLE ... ENGINE=tsdb` 即插即用。见下方 P34 节。

**核心类（计划）**：
```text
engine/spi/
├── EngineProvider.java        # 服务提供者接口：engineName + capability + create()
├── EngineCapability.java      # 能力声明矩阵（EnumSet<Capability>）
├── EngineRegistry.java        # 重构为 SPI 注册中心（内置 Provider + ServiceLoader 扫描 + 运行时注册）
└── spi/
    ├── RowMemProvider.java / RowDiskProvider.java / RowMvccProvider.java
    ├── ColMemProvider.java / ColDiskProvider.java
    └── MixProvider.java
infoschema/EngineViews.java    # SHOW ENGINES / information_schema.engines（P28 扩展）
```

**JDK 8 注意**：
- ServiceLoader（JDK 内置）扫描 `META-INF/services/com.github.obhen233.engine.spi.EngineProvider`；内置 Provider 走同路径（或静态预注册保兼容）。
- 能力矩阵用 `EnumSet<Capability>`，避免逐布尔字段膨胀。
- 自实现引擎可不依赖 diatom 内部实现（接口只依赖 JDK + 自有 byte[] 类型），P33 以最小示例引擎（如 `hash_mem`）验证 SPI 可插拔。

**验收标准**：
- 六大引擎全部经 SPI 注册，`mvn -o clean test` 全绿（行为零回归）。
- `CREATE TABLE ... ENGINE=unknown` 报 `unknown or unsupported engine`；能力不满足（对无 binlog 引擎执行 BACKUP）语句层明确报错。
- `CREATE DATABASE d DEFAULT ENGINE=row_disk` + `USE d` 后无 `ENGINE=` 建表走库默认引擎。
- `SHOW ENGINES` 列出 SPI 全部引擎 + 能力；SPI 示例最小引擎能建表 CRUD。
- 全套测试全绿（EngineSpiTest / EngineRegistryTest 扩展 / SpiExampleTest）。

**难度**：★★★★☆（SPI 抽取 + 能力矩阵 + 与 DDL/CBO/information_schema 集成；约束是既有六大引擎行为不变）

---

## P34 时序引擎 tsdb（EngineProvider SPI 第一个外部示例）`[x]` 已完成

**目标**：兑现 P33 预留的时序引擎任务——**`CREATE TABLE ... ENGINE=tsdb` 即插即用**，实现**追加写优化（时间序索引）**、**保留策略（RETENTION）**、**降采样（DOWNSAMPLE）**，AOF 持久化重启恢复。本阶段既是 P33 的「第一个外部示例引擎」，也构成独立的时序能力阶段。

**来源**：用户 2026-08-25 提出「时序引擎作为 p34」——P33 只做 SPI 抽取，时序引擎单独编号 P34；2026-08-25 实现完成（`engine/tsdb/TsdbEngine` + `TsdbProvider` + 通用表选项 `RETENTION n`/`DOWNSAMPLE n` 贯穿 Parser/CreateTableStmt/Executor/多库路由）。

**前置**：P33（EngineProvider/EngineCapability 预留位）、P4（StorageEngine/AofLog）、P7/P8（SQL 解析与执行）、P24（ENGINE= 子句）、P28（多库路由 MultiDbEngine）。

**核心设计**：
- **时间序索引**：主键 = 时间戳（INT/BIGINT 列，校验「必须是数值主键」），内存 `TreeMap<Long,Row>` 按解码后的 ts 升序（时间序）；单调递增写入命中热尾部为「追加」（O(1) 摊销，`appendCount`），乱序写支持但记 `oooCount`；全表扫描天然按时间序返回（无需排序）。
- **保留策略**：`RETENTION n` = 只保留 `ts >= 最新ts - n`；写入时惰性清理过期行（`headMap(watermark, false).clear()`）。
- **降采样**：`DOWNSAMPLE m` = 已完结时间桶 `floor(ts/m)` 每桶只保留最大 ts 的样本（latest-per-bucket，模拟冷区压缩）；当前桶保持全分辨率；乱序写回已完结桶时 `reCollapseBucket` 保不变式。
- **通用表选项贯通**：`StorageEngine` 新增默认 `createTable(Schema, String engineName, Map<String,String> options)`（默认忽略选项委托 2 参版，其它引擎零改动）；`CreateTableStmt` 增 `options` 字段；Parser 在 CREATE TABLE 表选项循环解析 `RETENTION n`/`DOWNSAMPLE n`（`=` 可选，负数报错）；Executor 原样转发；`MultiDbEngine`/`MixStorageEngine` 覆写 3 参版把选项转发到目标子引擎（关键：Executor 会把带数据目录的引擎包一层 MultiDbEngine，若未覆写则默认实现丢弃选项）。
- **持久化**：`dbPath/tsdb.aof`（AofLog + RowCodec + WalEntry，崩溃容忍 torn tail）+ `dbPath/tsdb-options.bin`（原子重写，存每表 RETENTION/DOWNSAMPLE 供重启恢复）；恢复 = options 目录预建空状态 + AOF 全量重放 + 清理崩溃窗口孤儿表 + 重做保留/降采样维护收敛。
- **能力声明**：`TsdbProvider.capability()` = ROW_STORED + MEMORY + PERSISTENCE + APPEND_ONLY + RETENTION_POLICY（P33 预留扩展位本次兑现）；`META-INF/services/...EngineProvider` 经 ServiceLoader 自动注册；`SHOW ENGINES` / `information_schema.engines` features 列可见。

**验收标准**：
- 10 个 `TsdbEngineTest` 全绿：SPI 自动发现 + 能力声明；SQL 端到端 CRUD（时间序点查/更新/删除/重复时间戳拒绝）；追加/乱序计数 + 时间序扫描；RETENTION 50；DOWNSAMPLE 10（每桶保留最大 ts）；RETENTION+DOWNSAMPLE 组合；AOF 重启恢复（数据 + 配置）；SHOW ENGINES/info_schema；非数值主键拒绝；负数选项拒绝。
- `mvn -o clean test` 全绿（1049 测试：core 998 / protocol 13 / jdbc 38），既有六大引擎行为零回归。

**难度**：★★★☆（时序索引 + 惰性维护 + 选项贯通多库路由；能力位 P33 已预留）

---

## 附：总体排期与依赖图

```text
阶段       依赖                大致内容量        难度
─────────────────────────────────────────────────────
P0  工程基础       —                小           ★
P1  页管理器       P0                中           ★★
P2  B+ 树         P1                中-大        ★★★★
P3  Buffer Pool   P1,P2             中           ★★★
P4  row_mem       P0,P2             中           ★★★
P5  WAL           P1,P3,P4          大           ★★★★★
P6  row_disk      P2,P3,P5,P4       大           ★★★★★
P7  SQL 解析器    P0,P4             中           ★★★
P8  执行器        P7,P4             中-大        ★★★★
P9  事务/MVCC     P5,P6,P8          大           ★★★★★
P10 网络层        P8,P9             中-大        ★★★★
P11 JDBC 驱动     P8,P9,P10         中           ★★★
P12 Web SQL 工具  P8,P10            中           ★★★
P13 权限管理      P7,P8,P9,P10-P12  大           ★★★★
P14 字符集管理    P0,P7,P8,P10,P11  大           ★★★★
P15 col_mem       P4,P8,P14         中           ★★★★
P16 col_disk      P1,P3,P5,P14,P15  大           ★★★★★
P17 优化器/CBO    P8,P4,P15,P16,P24 大           ★★★★★   ← 已完成（2026-08-18；贪心 CBO + EXPLAIN + 跨引擎 JOIN）
P18 同步/分片     P16,P17,P10       大           ★★★★★   ← 已完成（SHARD BY 哈希分片 + ConcatCursor 全局扫描 + ExecutorShardTest）
P19 集群/Raft     P10,P5            大           ★★★★★   ← 已完成（Raft 选举/复制/快照/故障转移 + Proxy 读写分离，RaftClusterTest 6 例）
P20 备份/恢复     P5,P6,P9          大           ★★★★★   ← 已完成（backup/ 全量+增量+Restore+Flashback+Binlog + SQL；复用 WAL 框架）
P21 扩展 SQL 能力 P7,P8,P9,P13      大           ★★★★★   ← 已完成（视图/存储过程/触发器/UDF 端到端 + 持久化，全套测试全绿）
P22 完整 DDL      P6,P7,P8,P9,P14   中           ★★★★    ← 引擎 catalog/索引 API 就绪，补 SQL
P23 序列/自增主键 P7,P8,P9,P22      中           ★★★     ← 已完成（表隐式序列 + NEXT VALUE FOR + LAST_INSERT_ID）
P24 混合模式 mix  P4,P6,P15,P16,P8  大           ★★★★    ← 已完成（MixStorageEngine 按表路由 + --db-mode；行式+列式同库，P17 前提）
P25 内存持久化    P5,P24,P15,P4     中           ★★★★    ← 已完成（persistence.mode 四模式，mix 必开，配置下发子引擎）
P25.2 表级懒加载  P25               中           ★★★★    ← 已完成（TableCatalog + per-table 快照/AOF，启动只读表目录）
P26 约束/分区/事件 P7,P8,P9,P22,P14   大           ★★★★★   ← 已完成（UNIQUE/FK 级联 + PARTITION BY HASH/RANGE + EVENT）
P27 分层存储      P25.2,P15,P16,P14 大           ★★★★★   ← 已完成（engine/hotcold 热区 TTL + 冷区 per-table 树 + 惰性降级，row/col 双引擎）
P28 多库+信息模式 P24,P25.2,P13,P23,P26,P29,P10  大   ★★★★★   ← 已完成（MultiDbEngine + DatabaseCatalog + InfoSchema 28 张虚拟表 + ExecutorMultiDb/InfoSchema 测试全绿）
P29 错误码体系    P7,P8,P13,P28            中           ★★★     ← 已完成（ErrorCode 常量表 + error_codes 可查 + 网络/JDBC/Web 出口同步，ErrorCodeTest 12 例）
P30 快吞慢吐      P20,P10,P11,P26,P28      大           ★★★★    ← 已完成（edge-sync 落地：sync/+etl/ + row_mem binlog + row_disk 批 fsync + durablePosition，2026-08-24）
P31 窗口/递归/函数 P8,P17,P14             中-大        ★★★★    ← 已完成（WindowOp + RecursiveCteOp + ParserWindowTest 13 + ExecutorWindowTest 20 + ExecutorCteTest 8 全绿）
P32 Hibernate+单jar P11,P23,P22,P14,P28   中           ★★★     ← 已完成（DiatomDialect + Resolver + ServiceContributor + diatom-all.jar 单 jar，2026-08-24）
P33 引擎 SPI      P4,P24,P28,P25,P22,P17  大           ★★★★    ← 已完成（EngineProvider/EngineCapability SPI + 六大引擎内置 Provider + HashMemProvider 示例，2026-08-24）
P34 时序引擎 tsdb  P33,P4,P7,P8,P24,P28    中           ★★★     ← 已完成（追加写时间序索引 + 保留策略 + 降采样 + AOF 重启恢复，2026-08-25）
```

### 里程碑建议

```text
里程碑 M1（P0-P4）   ：可运行的单机 CRUD + 内存引擎 → "跑得起来"
里程碑 M2（P5-P6）   ：WAL + 磁盘引擎 → "断电不丢数据"
里程碑 M3（P7-P8）   ：SQL 解析 + 执行 → "会说 SQL"
里程碑 M4（P9）      ：事务 + MVCC → "并发安全"
里程碑 M5（P10）     ：Netty 网络层 → "能远程访问"
里程碑 M6（P11-P12） ：JDBC 驱动 + Web SQL 工具 → "能被标准客户端/浏览器直连"
里程碑 M7（P13）      ：数据权限管理 → "有安全边界"（2026-08-20 已完成）
里程碑 M8（P14）      ：字符集与排序规则 → "不乱码"
里程碑 M9（P15-P16）  ：列存引擎 → "能分析"
里程碑 M10（P17-P19） ：优化器 + 同步 + 集群 → "工业级雏形"（2026-08-25 核实 P18/P19 已完成）
里程碑 M11（P20）      ：备份 + binlog + 时间点恢复 → "误删可回滚"（2026-08-20 核实已完成）
里程碑 M12（P21）      ：扩展 SQL 能力（方言/视图/存储过程/触发器/UDF） → "生产级 SQL"（2026-08-25 核实已完成）
里程碑 M13（P22）      ：完整 DDL（DROP/ALTER/TRUNCATE/索引/RENAME） → "能改表结构"
里程碑 M14（P23）      ：序列 + 自增主键 → "能自动生成主键"
里程碑 M15（P24）      ：混合模式 mix（行式+列式同库，mem/disk） → "行列共存一库"（2026-08-18 已完成）
里程碑 M16（P25）      ：内存引擎磁盘持久化（Redis 式快照/AOF） → "内存表也不丢数据"
里程碑 M16b（P25.2）   ：表级懒加载（启动只读表目录，行数据按表首次访问加载） → "大库启动秒级"（2026-08-18 已完成）
里程碑 M17（P26）      ：完整约束 + 分区 + 事件调度（UNIQUE/外键/分区/EVENT） → "完整性约束与高级对象"（2026-08-20 核实已完成）
里程碑 M18（P27）      ：分层存储（热/冷分离 + TTL + 惰性降级） → "1G/10G 内存表不启动加载"（2026-08-20 核实已完成）
里程碑 M19（P28）      ：多库 + information_schema（配置元数据 SQL 可查 + 引擎模式约束按库） → "能建多库、配置可查"（2026-08-25 核实已完成）
里程碑 M20（P29）      ：错误码体系（自维护 ErrorCode + 英文描述表 + 各出口同步） → "错误可程序化识别"（2026-08-25 核实已完成）
里程碑 M21（P30）      ：快吞慢吐（edge-sync：全量迁移 + binlog 增量同步 + 清洗作业） → "嵌入式采集+同步"（2026-08-24 已完成）
里程碑 M22（P31）      ：SQL99 窗口函数 + 递归查询 + 常用函数扩展 → "分析型 SQL 能力"（2026-08-25 核实已完成）
里程碑 M23（P32）      ：Hibernate 方言 + 单 jar 工程 → "ORM 直连、单 jar 即用"（2026-08-24 已完成）
里程碑 M24（P33）      ：核心引擎 SPI（EngineProvider + 六大内置参考实现，用户可自实现 + 时序引擎为后续任务） → "可插拔存储引擎"（2026-08-24 已完成）
里程碑 M25（P34）      ：时序引擎 tsdb（追加写时间序索引 + RETENTION + DOWNSAMPLE + AOF 重启恢复） → "能存时间序列"（2026-08-25 已完成）
```

### 最后提醒

```text
1. 每个阶段都要有可运行的验收物（单测 + 演示），不要追求一步到位。
2. 越往后越复杂，前 6 个阶段（P0-P6）是地基，务必打牢。
3. 全程坚持"手写字节编解码、禁用 Java 序列化、数据行用 byte[]"这三条铁律。
4. 卡住时就回到 db.md 对应章节看设计，再回来写代码。
```
