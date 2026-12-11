# Data Watermark

一个零依赖、Java 8 兼容的数据水印库：把可追溯的载荷（操作者、时间、批次号等）隐蔽地嵌入数据值中，在数据被增删、乱序、部分修改后仍能还原，用于泄露溯源与版权标记。

- **两种嵌入模式**：`bit-level`（每格 1 bit + 冗余投票 + CRC32，隐蔽、抗删）与 `simple`（每格嵌完整载荷，低容量门槛）
- **两种数据形态**：Table API（`List<Map>` + 列名）与 Values API（任意 `List<?>`）
- **两层入口**：`core.Watermarker`（内存数据、单块）与 `database.DatabaseWatermarker`（分块、跨块聚合、流式大表）
- **稳定键哈希分桶**（ADR-0002）：位槽按单元格内容认领，与行序无关 —— 任意位置增删行、整体乱序、追加新数据都不影响还原

## Maven 依赖

```xml
<dependency>
    <groupId>io.github.nameof</groupId>
    <artifactId>data-watermark</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

无第三方运行时依赖（MySQL 驱动与 JUnit 均为测试/可选依赖），Java 8+。

---

## 目录

- [一分钟总览](#一分钟总览)
- [核心概念](#核心概念)
  - [两种模式](#两种模式)
  - [水印策略](#水印策略)
  - [架构与包结构](#架构与包结构)
- [使用指南](#使用指南)
  - [场景 A：整表自动水印](#场景-a整表自动水印)
  - [场景 B：列级决策链（推荐）](#场景-b列级决策链推荐)
  - [场景 C：逐列自动 / 部分列 / 跳过列](#场景-c逐列自动--部分列--跳过列)
  - [场景 D：提取的三种粒度](#场景-d提取的三种粒度)
  - [场景 E：数据库门面（TableData + ColumnPlan）](#场景-e数据库门面tabledata--columnplan)
  - [场景 F：Values API（非表格数据）](#场景-fvalues-api非表格数据)
  - [场景 G：大表流式（回调 / Session）](#场景-g大表流式回调--session)
  - [场景 H：单独使用策略 / CSV 数据源](#场景-h单独使用策略--csv-数据源)
- [前置条件与限制](#前置条件与限制)
- [容量与鲁棒性（bit-level）](#容量与鲁棒性bit-level)
- [配置参数](#配置参数)
- [黑盒语义清单](#黑盒语义清单)
- [构建与测试](#构建与测试)
- [设计决策记录（ADR）](#设计决策记录adr)
- [License](#license)

---

## 一分钟总览

```java
// 姿势 1：全自动（不关心列，最小代码）—— 快速体验 / 小表
WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, cols, "WM-2026");

// 姿势 2：列级决策链（推荐）—— 分析 → 决策 → 执行
List<ColumnAnalysis> cols = watermarker.analyzeColumns(table, columnNames, "WM-2026");
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
WatermarkResult<List<Map<String, Object>>> r2 = watermarker.embed(table, plan, "WM-2026");
WatermarkResult<String> e2 = watermarker.extract(r2.getData(), plan);

// 姿势 3：数据库门面（TableData + ColumnPlan）—— 中小表 / 已整块在手
TableAnalysis analysis = dbWatermarker.analyze(chunk, "WM-2026");
DatabaseEmbedResult r3 = dbWatermarker.embed(chunk, "WM-2026",
        ColumnPlan.of(analysis.suggestPlan()));

// 姿势 4：大表流式（逐批喂入、逐批写回）—— 内存 O(批大小)
DatabaseEmbedResult total = dbWatermarker.embed(source, "WM-2026", plan,
        (modified, batch) -> writeBack(modified, batch.getInvolvedColumns()));
```

---

## 核心概念

### 两种模式

| | bit-level 模式 | simple 模式 |
|---|---|---|
| 每个单元格承载 | 1 bit | 完整载荷 |
| 编码机制 | 头部 + 载荷 + CRC32，稳定键哈希分桶，多数投票 | 每格独立编码，提取时多数投票 |
| 容量需求 | 高（每字节载荷约需 40 个独立投票者） | 低（有一格可嵌即可） |
| 鲁棒性 | 高：位槽由内容决定，**任意位置增删 / 乱序 / 追加**均不影响还原 | 高：每格独立，删一半仍可还原（可见标记者除外） |
| 隐蔽性 | 高（肉眼完全不可见） | 后缀标记可见；零宽填充不可见 |
| 选出方式 | `strategies == null` 时优先尝试，容量不足自动降级 simple | 显式指定 simple 类型，或 bit 容量不足时自动降级 |

> **bit-level 的位槽算法**：`slot = floorMod(mixHash(secret, stableKey(value)), 8 + N)`，
> 头部 8 槽、载荷 `N = (载荷字节+5)×8` 槽。`stableKey` 是剥离水印痕迹后的原值（数值经末位量化），
> 因此与单元格位置无关。详见 [ADR-0002](#设计决策记录adr)。

### 水印策略

内置 5 种，按数据类型自动分发（bit 策略注册顺序：Numeric → Latin → Chinese；simple：SuffixMarker → InvisiblePadding）：

| 原始数据 | 策略类 | WatermarkType | 效果示例 | 前提 |
|---|---|---|---|---|
| 中文文本 | `ChineseTextWatermarkStrategy` | `BIT_CHINESE_ZERO_WIDTH` | `"张三"` → `"张\u200B三"` | `String`，剥离载体后 ≥ 2 字符 |
| 拉丁文本 | `LatinTextWatermarkStrategy` | `BIT_LATIN_HOMOGLYPH` | `"John"` → `"Jоhn"`（о 为西里尔字母） | `String`，≥ 3 字符且含可替换字母 |
| 数值 | `NumericWatermarkStrategy` | `BIT_NUMERIC_LSB` | `123.45` → `123.44` / `123.46` | `Number` 或普通十进制字符串，末位绝对值 < 2^53，非 `NaN`/`Infinity`/`-0` |
| 任意文本 | `SuffixMarkerStrategy` | `SIMPLE_SUFFIX_MARKER` | `"张三"` → `"张[::载荷::]三"`（可见） | 非空 `String` |
| 任意文本 | `InvisiblePaddingStrategy` | `SIMPLE_INVISIBLE_PADDING` | 末尾追加零宽字符序列（不可见） | `String` |

> simple 两种策略都**只接受 `String`**；非字符串值（数值、日期、布尔）不会被 simple 策略改写。
> `canWatermark` 回答的是「能否嵌入」，并非互斥路由 —— 一个中文串会同时命中 Chinese 与两个 simple 类型。

### 架构与包结构

```
io.github.nameof.watermark/
├── core/                              # 核心层（与存储无关）
│   ├── Watermarker.java               # 统一核心 API（canWatermark / analyzeColumns / embed / extract）
│   ├── WatermarkConfig.java           # 配置（secret + minRepetition + chunkSize）
│   ├── WatermarkResult.java           # 操作结果 + 按列修改统计
│   ├── WatermarkType.java             # 水印类型枚举（Mode = BIT_LEVEL / SIMPLE）
│   ├── ColumnAnalysis.java            # 单列能力与容量分析
│   ├── bit/                           # bit 载体策略（每个值承载 1 bit）
│   │   ├── BitCarrierStrategy.java / BitEmbedResult.java
│   │   ├── ChineseTextWatermarkStrategy.java
│   │   ├── LatinTextWatermarkStrategy.java
│   │   └── NumericWatermarkStrategy.java
│   └── simple/                        # simple 策略（每个值承载完整载荷）
│       ├── SimpleWatermarkStrategy.java
│       ├── SuffixMarkerStrategy.java
│       └── InvisiblePaddingStrategy.java
├── io/                                # 表数据 DTO 与 CSV 数据源
│   ├── DataSource.java / TableData.java / CsvDataSource.java
└── database/                          # 数据库适配层（不依赖 JDBC / SQL）
    ├── ChunkSource.java               # 分块数据源接口（调用方实现）
    ├── ChunkEmbedCallback.java        # 逐块写回回调
    ├── DatabaseWatermarker.java       # 委托 core.Watermarker，含分块 + 聚合
    ├── WatermarkSession.java          # 显式流式会话（feed / finish）
    ├── TableAnalysis.java / ColumnPlan.java
    ├── DatabaseEmbedResult.java       # 嵌入结果（含 modifiedTable 用于写回）
    └── DatabaseExtractResult.java     # 提取结果（多数投票 payload + 加权 confidence）
```

| 层 | 职责 | 粒度 |
|---|---|---|
| 载体层（`core.bit` / `core.simple`） | 在单个值中隐蔽嵌入 / 提取 1 bit 或完整载荷 | 单值 |
| 编码层（`core.Watermarker`） | 载荷 → bit 流 → 冗余分布（8 槽头部、稳定键分桶、多数投票、CRC32） | 数据集 |
| 数据源层（`io`） | 表数据读取与写回（CSV；JDBC 由调用方实现） | 表 |
| 适配层（`database`） | 分块嵌入 / 提取 + 跨块聚合统计，对底层数据源零知识 | 分块 |

---

## 使用指南

以下场景均为调用方视角的可运行片段。所有 `embed` 都返回**新表**，输入数据不会被原地修改。

### 场景 A：整表自动水印

**适用**：不挑列、数据量适中、追求零决策成本。

```java
Watermarker watermarker = new Watermarker(new WatermarkConfig("my-secret"));
List<String> cols = Arrays.asList("name", "remark");

WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, cols, "WM-2026");
if (r.isSuccess()) {
    List<Map<String, Object>> watermarked = r.getData();   // 新表对象；原 table 未被修改
    r.getWatermarkType();      // 本次主策略，如 BIT_CHINESE_ZERO_WIDTH
    r.getRepetition();         // bit 模式下的重复因子 R
    r.getModifiedCellsByColumn();  // {name=..., remark=...}
    r.getModifiedRowCount();       // 实际被改动的行数
}

// 提取（自动尝试 bit 与 simple 两档，取置信度高者）
WatermarkResult<String> e = watermarker.extract(watermarked, cols);
String payload = e.getData();   // "WM-2026"；失败时 isSuccess()=false
e.getConfidence();              // 0-100
```

**约束**：secret 嵌入/提取必须一致；载荷 ≤ 250 字节；bit 模式需要足够「内容互不相同」的单元格（见[容量速查](#容量速查bit-模式)）。

### 场景 B：列级决策链（推荐）

**适用**：想精确控制每列的策略。分三步：分析 → 决策 → 执行。

**第 1 步：分析**（API 告诉你每列能用什么、容量够不够）

```java
List<ColumnAnalysis> analyses = watermarker.analyzeColumns(table, columnNames, "WM-2026");
for (ColumnAnalysis ca : analyses) {
    ca.getColumn();                // 列名
    ca.getSupportedTypes();        // 该列支持的策略（注册序）
    ca.getMatchedCellsByType();    // 每种类型命中的非 null 格数
    ca.getMatchedCells(t);         // 指定类型的命中格数
    ca.getNonNullCells();          // 非 null 单元格数
    ca.getDistinctVoters();        // 列内独立投票者数（同值只算 1 票）
    ca.getRepetitionFor(7);        // 7 字节载荷下的重复因子 R
    ca.getMaxBitPayloadBytes();    // 该列 bit 模式最大载荷字节数
}
```

`getSupportedTypes()` 是**无过滤并集**：任一格命中即入选。用 `getMatchedCellsByType()` 做二次决策：

```java
// remark 列 = ["备注1","备注2","备注3","abcd"] →
//   supportedTypes=[LATIN, CHINESE, SUFFIX, INVISIBLE]，LATIN 只命中 1 格（孤例）
int latin = ca.getMatchedCells(WatermarkType.BIT_LATIN_HOMOGLYPH);
int chinese = ca.getMatchedCells(WatermarkType.BIT_CHINESE_ZERO_WIDTH);
if (chinese > latin * 10) {
    plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
}
```

> 计数口径：`canWatermark` 是「能否嵌入」而非互斥路由。simple 对任意非空字符串恒命中，
> 占比恒等于 `nonNullCells`；**bit 类型之间的占比对比最有价值**。

**第 2 步：调用方决策**（纯业务代码，库不介入）

```java
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
plan.put("audit",  Arrays.asList(WatermarkType.SIMPLE_SUFFIX_MARKER));  // 可见标记
// score 不放入 plan → 完全不参与；也可用 tableAnalysis.suggestPlan() 采纳库的建议
```

**第 3 步：执行 + 观察按列统计**

```java
WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, plan, "WM-2026");
r.getModifiedCellsByColumn();  // {remark=1200, audit=600}
r.getModifiedRowCount();       // 1200（实际改动行数，≠ 处理行数）

WatermarkResult<String> e = watermarker.extract(r.getData(), plan);  // plan 与嵌入端对应
```

### 场景 C：逐列自动 / 部分列 / 跳过列

```java
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", null);   // null = 该列逐列自动（bit 优先，容量不足降级 simple）
plan.put("tag",    null);
plan.put("cached_text", Collections.emptyList());  // 空列表 = 显式跳过该列
// 计划外的列同样不参与

WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, plan, "WM-2026");
```

**与场景 A 的语义差异（重要）**：场景 A 的自动是**全局**的 —— 所有列合并算容量，一列富余会「抬」起别的列（整批要么全 bit 要么全 simple）；本场景的 `null` 是**逐列**评估。列能力差异大时请用本场景。

不匹配的类型组合会**安全失败**而非破坏数据：给数值列配 simple 策略 → 返回 `failure("没有找到可嵌入水印的单元格")`，原数据分毫未动。

### 场景 D：提取的三种粒度

```java
// 1) 全自动提取（不知道当初怎么嵌的）
WatermarkResult<String> e1 = watermarker.extract(data, allColumnNames);

// 2) 白名单提取（确认嵌入方式时，缩小候选、防误判）
WatermarkResult<String> e2 = watermarker.extract(data, cols,
        Collections.singletonList(WatermarkType.SIMPLE_INVISIBLE_PADDING));

// 3) 列级计划提取（与嵌入 plan 对应；只看指定列）
WatermarkResult<String> e3 = watermarker.extract(data, plan);

e1.isSuccess();  e1.getData();  e1.getConfidence();  e1.getWatermarkType();
```

**黑盒须知**：
- 提取失败 ≠ 数据坏了 —— 可能是 secret 不对、列集合不对、或数据被改到票数不足；
- bit 列的超集提取要小心：把**从未嵌入过**的 bit 列加进提取计划，其「0 票」会稀释多数投票（simple 列的超集是安全的，痕迹探测对未嵌入列不投票）；
- 提取端白名单是**候选过滤**而非逐格路由（simple 按实际痕迹探测，bit 按白名单过滤），无需与嵌入端逐格一致。

### 场景 E：数据库门面（TableData + ColumnPlan，ETL/持久化推荐）

```java
DatabaseWatermarker dbWm = new DatabaseWatermarker(new WatermarkConfig("my-secret"));
TableData chunk = ...; // 来自 CsvDataSource / 你实现的 DataSource / ETL 管道

TableAnalysis analysis = dbWm.analyze(chunk, "WM-2026");
//   analysis.getColumns()             → 逐列 ColumnAnalysis
//   analysis.getGlobalDistinctVoters()→ 跨列全局去重的联合投票者数（多列联合 bit 容量口径）
//   analysis.column("remark")         → 按列名取单列分析
//   analysis.suggestPlan()            → 启发式建议：容量够→bit；不够→simple；都不行→空

Map<String, List<WatermarkType>> suggested = analysis.suggestPlan();
// 注意：suggestPlan 可能给出空策略列表（建议该列不参与），而 ColumnPlan.of 拒绝空列表 → 先过滤
Map<String, List<WatermarkType>> filtered = new LinkedHashMap<>();
for (Map.Entry<String, List<WatermarkType>> en : suggested.entrySet()) {
    if (!en.getValue().isEmpty()) filtered.put(en.getKey(), en.getValue());
}
ColumnPlan plan = ColumnPlan.of(filtered);   // 或自行构造 / ColumnPlan.auto()

DatabaseEmbedResult r = dbWm.embed(chunk, "WM-2026", plan);
TableData modified = r.getModifiedTable();   // 深拷贝语义：必须用此对象写回；输入 chunk 未被修改

// 写回（只 UPDATE 被修改的列，缩小改动范围）
Map<String, Integer> byColumn = r.getCellsModifiedByColumn();
int rows = r.getModifiedRowCount();          // 实际被改的行数

DatabaseExtractResult e = dbWm.extract(modified, plan);
e.getPayload().orElse(null);                 // Optional<String>
e.getConfidence();
```

`ColumnPlan` 两种形态：`auto()`（等同整批自动）、`of(map)`（显式列计划；构造时校验 null/空 map、空列名、空策略列表、null 元素，均抛 `IllegalArgumentException`）。

**`DatabaseEmbedResult` 字段速查**：

| 字段 | 含义 |
|---|---|
| `getModifiedTable()` | 修改后的数据（单块成功时非 null；**失败或跨批聚合时为 null**） |
| `getCellsModifiedByColumn()` | 每列实际修改格数 |
| `getModifiedRowCount()` | 实际被改动的行数 |
| `getRowsModified()` | 旧字段：处理过的行数（含未修改行），保留兼容 |
| `getCellsModified()` | 修改格数总数（= 按列之和） |
| `getInvolvedColumns()` | 涉及的列清单（跨块并集） |
| `getStrategyUsage()` | 每种策略的用量 |
| `getFailedChunks()` / `hasFailures()` | 失败批数 / 是否有批失败 |

### 场景 F：Values API（非表格数据）

```java
Watermarker watermarker = new Watermarker(new WatermarkConfig("my-secret"));

// 任意值序列：JSON 数组元素、文档字符串、List<String>……
List<String> fields = Arrays.asList("张三", "李四", "王五", ...);
WatermarkResult<List<Object>> r = watermarker.embed(fields, "WM-2026");
WatermarkResult<String> e = watermarker.extract(r.getData());
// 显式指定候选类型时用 extractValues（值序列的 extract 重载因泛型擦除冲突而单列）
WatermarkResult<String> e2 = watermarker.extractValues(r.getData(),
        Collections.singletonList(WatermarkType.SIMPLE_INVISIBLE_PADDING));
```

无需列名；bit 槽位由每个值自身内容的稳定键决定，允许增删值、乱序（ADR-0002）。`Table API` 与 `Values API` 共用同一套核心算法，只是外部数据形态不同。

### 场景 G：大表流式（回调 / Session）

**适用**：表大到不能整表进内存（ETL 管道、数据脱敏平台）。内存 O(批大小)：读一块、改一块、写一块。

**接法 1：回调版（最省代码，推荐）**

```java
DatabaseWatermarker dbWm = new DatabaseWatermarker(new WatermarkConfig("my-secret"));
ColumnPlan plan = ...;   // 场景 E 的三步决策链

// embed 负责「循环 + 关源」；回调里做写回
DatabaseEmbedResult total = dbWm.embed(source, "WM-2026", plan, (modifiedChunk, batch) -> {
    updater.updateById(modifiedChunk.getRows(), batch.getInvolvedColumns());
});

total.getChunksProcessed();   // 成功批数
total.getRowsModified();      // 处理过的行数（仅成功批）
total.getCellsModified();     // 实际改动格数（跨批求和）
total.getFailedChunks();      // 失败批数（漏嵌必须能从返回值看出来）
total.getModifiedTable();     // 恒为 null —— 数据已逐块交出，不再保留合并表
```

回调抛异常（如 DB 写失败）→ **中断循环**、`close()` 关源、异常原样抛给调用方。已回调的批视为已写回，需自行保证幂等或事务。

**接法 2：显式会话（需要按批判断 / 记录失败 / 自己控制循环时）**

```java
WatermarkSession session = dbWm.newEmbedSession("WM-2026", plan);  // plan 可为 null = auto
int batchNo = 0;

try (ChunkSource src = new MyJdbcChunkSource(conn, "orders", 2000)) {
    while (src.hasNext()) {
        DatabaseEmbedResult batch = session.feed(src.nextChunk());
        TableData modified = batch.getModifiedTable();
        batchNo++;
        if (modified == null) {   // 本批失败：无可用单元格 / 容量不足 / 载荷超长
            log.warn("batch#{} 未嵌入（{} 行），需单独处理", batchNo, batch.getRowsModified());
            continue;             // 不抛异常，后续批照常继续
        }
        updater.updateById(modified.getRows(), batch.getInvolvedColumns());
    }
}

DatabaseEmbedResult total = session.finish();   // 幂等：二次调用返回同一份缓存
session.getBatchesFed();     // 喂入批数（含失败）
session.getFailedBatches();  // 失败批数
```

**四条硬约束**：

1. **每块独立嵌入**完整载荷 + 完整头部 → 与「整表一次性 `embed(TableData, …)`」**不等价**；等价于调用方自己逐批 embed 再聚合。想一次成型请用单块 API（场景 E）。
2. **失败批**：`feed` 返回 failure（`getModifiedTable() == null`）、不抛异常、不触发回调、**不计入聚合**，只累加 `getFailedChunks()` / `getFailedBatches()`。
3. **状态机**：`finish()` 之后再 `feed` 抛 `IllegalStateException`；一个会话只服务一张表，**非线程安全**。
4. **深拷贝**：输入块不会被原地修改，写回必须用 `getModifiedTable()`。

**提取侧不变**（只读、无写回），两种写法都可用：

```java
DatabaseExtractResult r = dbWm.extract(source);        // 内部逐块 extract + 跨块多数投票
r.getPayload().orElse(null);
r.getConfidence();

// 或手动逐块（例如每批需要落审计日志时）
List<DatabaseExtractResult> partials = new ArrayList<>();
try (ChunkSource src = new MyJdbcChunkSource(conn, "orders", 2000)) {
    while (src.hasNext()) partials.add(dbWm.extract(src.nextChunk()));
}
DatabaseExtractResult agg = DatabaseWatermarker.aggregateExtract(partials);
```

**JDBC 接入提示**：`ChunkSource` 由调用方实现（库不提供生产实现，接口 javadoc 有参考实现）。若表里有 enum / 定长 CHAR / 数值列不宜嵌入，用「列投影装饰器」包一层再交给 `embed`，避免写回时污染不可嵌列。

### 场景 H：单独使用策略 / CSV 数据源

策略是纯单值变换，可直接使用（bit 策略单值嵌 1 bit，`seed` 决定单值内落点，无冗余保护）：

```java
import io.github.nameof.watermark.core.bit.*;
import io.github.nameof.watermark.core.simple.*;

ChineseTextWatermarkStrategy strategy = new ChineseTextWatermarkStrategy();
BitEmbedResult br = strategy.embed("张三", 1, "secret", 42L);
if (br.isEmbedded()) {
    String embedded = (String) br.getValue();   // → "张\u200C三"
    int bit = strategy.extract(embedded, "secret", 42L);  // → 1
}

SuffixMarkerStrategy suffix = new SuffixMarkerStrategy();
String s = suffix.embed("张三", "operator:zhangsan", "secret", 0L);
String payload = suffix.extract(s, "secret", 0L);  // → "operator:zhangsan"
```

CSV 数据源（`CsvDataSource(baseDir)` 以目录为基准；按 RFC 4180 解析，字段内换行/逗号安全）：

```java
try (CsvDataSource csvSource = new CsvDataSource("/data/csv")) {
    TableData tableData = csvSource.readTable("source_data");
    List<String> columns = Arrays.asList("name", "address");

    Watermarker watermarker = new Watermarker(new WatermarkConfig("my-secret"));
    WatermarkResult<List<Map<String, Object>>> r =
            watermarker.embed(tableData.getRows(), columns, "operator:zhangsan");
    if (!r.isSuccess()) throw new IllegalStateException("嵌入失败: " + r.getMessage());

    TableData watermarked = new TableData("source_data_watermarked",
            tableData.getColumnNames(), r.getData());
    csvSource.writeTable(watermarked, "source_data_watermarked");

    TableData verification = csvSource.readTable("source_data_watermarked");
    WatermarkResult<String> result = watermarker.extract(verification.getRows(), columns);
    System.out.println("载荷: " + result.getData());
}
```

> CSV 数据源不支持 WHERE 条件（`readTable(name, where)` 传非空条件抛 `UnsupportedOperationException`）；
> `null` 写回为空串，读回是 `""`。JDBC 场景请自行实现 `io.DataSource` 或 `database.ChunkSource`，
> 仓库测试源集里的 `JdbcDataSource` 仅作测试 fixture，不随发布产物提供。

---

## 前置条件与限制

### 数据类型要求

| 策略 | 适用类型 | 最小要求 | 说明 |
|---|---|---|---|
| 中文零宽字符 | `String` | 剥离载体后 ≥ 2 字符 | 在文字间插入 U+200B/U+200C |
| 拉丁同形字 | `String` | ≥ 3 字符且含 a/e/o/p/c/x/A/B/C/E/O/P | 替换为视觉相同的西里尔字母 |
| 数值末位微扰 | `Number` / 普通十进制字符串 | 末位绝对值 < 2^53 | 拒收 `NaN`/`Infinity`、非十进制（如 `0x1A`）、`-0`；纯整数列会 ±1 |
| 后缀标记（simple） | 非空 `String` | 字段剩余长度 ≥ 标记长度 | 追加 `[::载荷::]`（载荷 +6 字符），肉眼可见 |
| 隐形填充（simple） | `String` | 字段剩余长度 ≥ 载荷×8+1 | 追加零宽字符序列 |

**不支持**：`DATE`/`DATETIME`/`TIMESTAMP`、布尔、BLOB/二进制、enum、定长 CHAR（对标称长度敏感的列）。这些列请用列投影排除。纯整数（精度 0）末位微扰会改变整数值 ±1，可能影响业务逻辑。

### 数据库编码要求

| 策略 | MySQL 列编码 | 原因 |
|---|---|---|
| 中文零宽字符 / 拉丁同形字 / 隐形填充 | ≥ `utf8`（utf8mb3 即可） | 零宽字符与西里尔字母在 BMP 内，3 字节 |
| 数值末位微扰 / 后缀标记 | 无要求 | 不改变字符集 |

> 只要计划用零宽字符或同形字策略，列编码必须 `utf8` / `utf8mb4`；`ascii`/`latin1` 会丢失零宽字符导致水印无法提取。
> JDBC 连接串需包含 `characterEncoding=UTF-8`（Java 标准名，**不是** `utf8mb4`）。

### 数据完整性影响

| 策略 | 对原值的影响 | 下游是否可感知 |
|---|---|---|
| 中文零宽字符 | `length()` +1 | `equals()` 不等；`trim()` 不影响 |
| 拉丁同形字 | 字符编码改变、视觉不变 | `equals()` 不等；肉眼不可见 |
| 数值末位微扰 | ±1 个最小精度单位 | 数值比较可发现 |
| 后缀标记 | 变长 +6+载荷字符 | 肉眼可见 |
| 隐形填充 | 变长 +载荷×8+1 字符 | `equals()` 不等；肉眼不可见 |

> **提取前置**：不要对含水印的文本运行「清除所有零宽字符」的清洗逻辑 —— 它会抹掉 bit 载体与隐形填充。
> 库内部只清除自身写入的痕迹（`Chinese` 只碰 U+200B/U+200C，`InvisiblePadding` 只认串尾结构），
> emoji 中的 ZWJ（U+200D）与双向标记（U+200E/F）会被当作正文保留。

---

## 容量与鲁棒性（bit-level）

### 容量公式

```
编码后字节数 = 载荷 UTF-8 字节数 + 5（1 字节长度头 + 4 字节 CRC32）
载荷 bit 数 N = 编码后字节数 × 8
槽位总数     = 8（头部）+ N
重复因子 R   = 独立投票者数 ÷ 槽位总数
要求 R ≥ minRepetition（默认 5）
```

> ⚠️ **「独立投票者」不是「单元格数」**：位槽按剥离痕迹后的原值稳定键认领，
> **内容相同、或数值末位量化后相同的单元格共享同一槽位，只贡献 1 票**。
> 典型陷阱：连续自增数值列（10001/10002 量化后相撞）有效冗余腰斩，建议用不连续的取值。
> 跨列相同值也只算 1 票 —— 多列联合容量请用 `watermarker.countDistinctVoters(table, cols)`
> 或 `TableAnalysis.getGlobalDistinctVoters()`。

### 容量速查（bit 模式）

`minRepetition=5`，行数按「3 列 / 5 列均可嵌且内容互不相同」估算：

| 载荷 | UTF-8 字节 | 编码后 | 载荷 bits | 槽位总数 | 需要独立投票者 | 3 列行数 | 5 列行数 |
|---|---|---|---|---|---|---|---|
| `A` | 1 | 6 | 48 | 56 | 280 | 94 | 56 |
| `ABC` | 3 | 8 | 64 | 72 | 360 | 120 | 72 |
| `操作员` | 9 | 14 | 112 | 120 | 600 | 200 | 120 |
| 10 个汉字 | 30 | 35 | 280 | 288 | 1440 | 480 | 288 |
| `operator:zhangsan\|company:ACME` | 31 | 36 | 288 | 296 | 1480 | 494 | 296 |
| 50 个汉字 | 150 | 155 | 1240 | 1248 | 6240 | 2080 | 1248 |
| 极限（250 字节） | 250 | 255 | 2040 | 2048 | 10240 | 3414 | 2048 |

> 不是所有单元格都能嵌：中文 ≥2 字符、拉丁 ≥3 字符且含可替换字母、整数列精度 0。建议多预留 20–30% 行数。
> 载荷上限 250 字节（251+5=256 会让 8-bit 长度字段溢出）。

### 鲁棒性（容错率）

鲁棒性由 **重复因子 R** 决定。由于位槽由内容决定、不随位置漂移，**未被删除的单元格投的票永远正确**，
删除只是让对应槽少几票；某位一票不剩时靠 CRC32 兜底穷举补全（上限 12 位）。

| 重复因子 R | 理论最大容忍比例 | 建议安全线 | 适用场景 |
|---|---|---|---|
| R=3 | 66% | ~40% | 数据量紧张，最低保障 |
| R=5（默认） | 80% | ~50% | **常规使用推荐** |
| R=8 | 87.5% | ~60% | 高健壮性需求 |
| R=10 | 90% | ~70% | 极端场景 |

实测回归覆盖：删头部 20% / 删尾部 20% / 随机删 50% / 整体乱序 / 追加无水印行，均可还原
（`WatermarkerTest.testBitLevelSurvivesHeadTailAndRandomDeletion`）。

**一张 800 行 × 3 列的表**（内容互不相同），31 字节载荷：
独立投票者 ≈ 2400，槽位 = 8 + 288 = 296，R ≈ 8 → 随机删掉一半行后每槽仍剩约 4 票，可正常多数投票还原。

---

## 配置参数

```java
WatermarkConfig config = new WatermarkConfig("your-secret-key");                 // minRepetition=5, chunkSize=2000
WatermarkConfig config = new WatermarkConfig("your-secret-key", 8);              // 指定最小重复因子（≥3）
WatermarkConfig config = new WatermarkConfig("your-secret-key", 5, 2000);        // 再指定切片行数
```

| 参数 | 默认值 | 约束 | 说明 |
|---|---|---|---|
| `secret` | 必填 | 非空 | bit 模式决定槽位置乱与载荷密钥流，提取必须一致；simple 模式仅决定标记位置 |
| `minRepetition` | 5 | ≥ 3 | 每 bit 的最小独立投票者数，越大越健壮、容量越小 |
| `chunkSize` | 2000 | ≥ 1 | 大数据切片行数（`ChunkSource` 实现可参考此值） |

---

## 黑盒语义清单

1. **深拷贝**：所有 `embed` 都不改输入；写回必须用 `getData()` / `getModifiedTable()`；
2. **失败安全**：无匹配单元格、容量不足、载荷超长等一律返回 failure 结果（不抛异常、不改数据）；
3. **计划语义**：`null` = 该列逐列自动；空列表 = 跳过；计划外列不受影响；混合 bit+simple 计划串行执行，任一路径失败则整体失败；
4. **统计口径**：`getModifiedRowCount()` / `getModifiedCellsByColumn()` 是真实改动数；`getRowsModified()`（DB 层）是处理过的行数（历史语义）；
5. **老数据兼容**：bit 槽位算法稳定（ADR-0002），新旧 API 嵌入的数据互相可提取；
6. **流式语义**：`WatermarkSession` / 回调版 = 逐批独立嵌入完整载荷 + 头部，与整表一次嵌入不等价；失败批不入聚合；旧的 `embed(ChunkSource, …)` 无回调重载已删除；
7. **已知限制**：simple 的标记落点由 secret + seed 决定，同一值重复嵌入幂等；bit 模式的容量按独立投票者而非行数计，连续数值列有效冗余会下降；载荷 ≤ 250 字节。

---

## 构建与测试

```bash
mvn test                          # 全量测试（含 JaCoCo 覆盖率报告 target/site/jacoco/index.html）
mvn test -Dtest=ClassName         # 单测
```

- JDK 8+，Maven 3.x。
- MySQL 集成测试（真实库 `localhost:3306/hxl/user_info_watermark`）在服务不可达时自动跳过；
  服务可用时 3 个用例会实际读写数据库，并在 `@After` 恢复快照，不污染用户数据。
- 诊断程序位于 `src/test/java/io/github/nameof/watermark/diag/`（带 `main`，不被 `mvn test` 执行）：
  `SeedDiag`（ADR-0002 取证）、`MinDeleteDemo` / `MinDeleteDemoDb`（删行鲁棒性）、`InvisiblePaddingCheck`。
  运行：`mvn test-compile` 后 `java -cp "target/classes;target/test-classes" <全限定名>`；
  完整 classpath 可用 `mvn dependency:build-classpath -Dmdep.outputFile=target/cp.txt` 生成。

---

## 设计决策记录（ADR）

- [ADR-0001：Core API 接受 `List<?>` 而非表格](docs/adr/0001-core-api-list-values.md) —— Values API 与 Table API 并列的由来；
- [ADR-0002：位槽从「位置取模」改为「稳定键哈希分桶」](docs/adr/0002-bit-slot-alignment-deletion-robustness.md) —— 删除鲁棒性修复的完整取证与落地记录。

---

## License

MIT
