# data-watermark API 调用示例（黑盒 Review 版）

> 2026-12-02。对应列级 API + 流式大表 API 落地后的最新调用面。
> 每个场景均为**调用方视角**的完整可运行片段；项目内部实现细节不在本文范围。
> 全量测试 **244/244 通过**（含 3 个真实 MySQL 集成用例，2026-12-02）。

## 0. 一分钟总览：四种使用姿势

```java
// 姿势 1：全自动（不关心列，最小代码）—— 适合快速体验 / 小表
WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, cols, "WM-2026");

// 姿势 2：列级决策链（推荐）—— 分析 → 调用方决策 → 执行
List<ColumnAnalysis> cols = watermarker.analyzeColumns(table, columnNames, "WM-2026");
//   ... 调用方按业务决策每列用什么策略 ...
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
WatermarkResult<List<Map<String, Object>>> r2 = watermarker.embed(table, plan, "WM-2026");

// 姿势 3：数据库门面（TableData + ColumnPlan）—— 中小表 / 已整块在手
TableAnalysis analysis = dbWatermarker.analyze(chunk, "WM-2026");
DatabaseEmbedResult r3 = dbWatermarker.embed(chunk, "WM-2026", ColumnPlan.of(analysis.suggestPlan()));

// 姿势 4：大表流式（逐批喂入、逐批写回）—— 内存 O(批大小)，见场景 H
DatabaseEmbedResult total = dbWatermarker.embed(source, "WM-2026", plan, (modified, batch) ->
    writeBack(modified, batch.getCellsModifiedByColumn()));
```

---

## 场景 A：整表自动水印（最小用法）

**适用**：不挑列、数据量适中、追求零决策成本。

```java
Watermarker watermarker = new Watermarker(new WatermarkConfig("my-secret"));
List<String> cols = Arrays.asList("name", "remark");

WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, cols, "WM-2026");
if (r.isSuccess()) {
    List<Map<String, Object>> watermarked = r.getData();   // ⚠️ 新表对象；原 table 未被修改
    r.getWatermarkType();   // 本次使用的主策略，如 BIT_CHINESE_ZERO_WIDTH
    r.getRepetition();      // bit 模式下的重复因子 R（越大越抗删）
}

// 提取（自动尝试 bit 与 simple 两档，取置信度高者）
WatermarkResult<String> e = watermarker.extract(watermarked, cols);
String payload = e.getData();        // "WM-2026"；失败时 isSuccess()=false
e.getConfidence();                   // 0-100
```

**约束**：secret 嵌入/提取必须一致；载荷 ≤ 250 字节；bit 模式需要足够"内容互不相同"的单元格（见场景 H 容量速查）。

---

## 场景 B：列级决策链（推荐用法）

**适用**：调用方想精确控制每列的策略——这是本次重构的核心能力。

### 第 1 步：分析（API 告诉你每列能用什么、容量够不够）

```java
List<ColumnAnalysis> analyses = watermarker.analyzeColumns(table, columnNames, "WM-2026");
for (ColumnAnalysis ca : analyses) {
    ca.getColumn();            // 列名
    ca.getSupportedTypes();    // 该列支持哪些策略（注册序），如 [BIT_CHINESE_ZERO_WIDTH, SIMPLE_...]
    ca.getMatchedCellsByType();// 每种类型命中的非 null 格数（Map<WatermarkType,Integer>，缺键=0）
    ca.getMatchedCells(t);     // 指定类型的命中格数（便捷方法）
    ca.getNonNullCells();      // 非 null 单元格数
    ca.getDistinctVoters();    // 该列独立投票者数（同值只算 1 票）
    ca.getRepetitionFor(7);    // 用 7 字节载荷估算 bit 重复因子 R
    ca.getMaxBitPayloadBytes();// 该列 bit 模式能承载的最大载荷字节数
}
```

**注意 supportedTypes 是无过滤并集**：任一格命中即入选。用 `getMatchedCellsByType()` 的占比做二次决策：

```java
// 例：remark 列 = ["备注1","备注2","备注3","abcd"] → 分析结果：
//   supportedTypes = [BIT_LATIN_HOMOGLYPH, BIT_CHINESE_ZERO_WIDTH, SIMPLE_...]
//   matchedCellsByType = {LATIN=1, CHINESE=4, SUFFIX=4, INVISIBLE=4}
// Latin 只命中 1 个孤例，不足以单独支撑水印 → 决策只规划 Chinese：
int latin = ca.getMatchedCells(WatermarkType.BIT_LATIN_HOMOGLYPH);
int chinese = ca.getMatchedCells(WatermarkType.BIT_CHINESE_ZERO_WIDTH);
if (chinese > latin * 10) {
    plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
}
// 计数口径提示：canWatermark 是"能否嵌入"非互斥——中文串同时命中 Chinese 和
// 两个 simple（simple 占比恒等于 nonNullCells，参考意义有限）；bit 类型之间的对比最有价值。
```

### 第 2 步：调用方决策（纯业务代码，库不介入）

```java
// 例：remark 列用中文零宽（高隐蔽）；score 列数值太小容量不足 → 不参与；audit 列用可见标记明示版权
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
plan.put("audit",  Arrays.asList(WatermarkType.SIMPLE_SUFFIX_MARKER));          // 可见标记
// score 不放入 plan → 该列完全不参与
```

（也可以直接采纳库的建议：`Map<String, List<WatermarkType>> plan = tableAnalysis.suggestPlan();`，见场景 G。）

### 第 3 步：执行 + 观察按列修改统计

```java
WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, plan, "WM-2026");

r.getModifiedCellsByColumn();  // {remark=1200, audit=600} —— 每列实际被改的单元格数
r.getModifiedRowCount();       // 1200 —— 实际被改动的行数（≠处理行数！）
r.getData();                   // 水印后的新表（原 table 未动）

// 提取：plan 与嵌入端对应（白名单是候选过滤，不必逐格一致）
WatermarkResult<String> e = watermarker.extract(r.getData(), plan);
```

---

## 场景 C：混合"能力"列——null 表示逐列自动

**适用**：列的能力差异大（有的列容量够走 bit、有的列只能降级 simple），希望**逐列**自动决策而不是"一刀切"。

```java
// null = 该列自动选择（按该列单独评估：bit 优先，容量不足降级 simple）
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", null);   // 600 独立投票者 → 自动选中 BIT_CHINESE_ZERO_WIDTH
plan.put("tag",    null);   // 仅 100 投票者 → bit 容量不足 → 自动降级 SIMPLE_*

WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, plan, "WM-2026");
// 结果：remark 走 bit（零宽痕迹），tag 走 simple（可见 [:: 载荷]），一列一策、行为可预测
```

**与场景 A 的语义差异（重要）**：场景 A 的自动是**全局**的——所有列合并算容量，一个列容量富余会"抬"起别的列（整批要么全 bit 要么全 simple）；本场景的 null 是**逐列**评估。列能力差异大时请用本场景。

---

## 场景 D：只嵌入部分列 / 显式跳过某列

```java
Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
plan.put("cached_text", Collections.emptyList());   // 空列表 = 显式跳过该列
// 其余列不在 plan 中 → 同样不参与

WatermarkResult<List<Map<String, Object>>> r = watermarker.embed(table, plan, "WM-2026");
r.getModifiedCellsByColumn();  // 只有 remark；cached_text 绝不会被改
```

不匹配的类型组合会**安全失败**而非破坏数据：如给数值列配 SIMPLE 策略（两者不兼容）→ 返回 `failure("没有找到可嵌入水印的单元格")`，原数据分毫未动。

---

## 场景 E：提取的三种粒度

```java
// 1) 全自动提取（不知道当初怎么嵌的）
WatermarkResult<String> e1 = watermarker.extract(data, allColumnNames);

// 2) 白名单提取（确认嵌入方式时，缩小候选、防误判）
WatermarkResult<String> e2 = watermarker.extract(data, cols, 
        Collections.singletonList(WatermarkType.SIMPLE_INVISIBLE_PADDING));

// 3) 列级计划提取（与嵌入 plan 对应；只看指定列）
WatermarkResult<String> e3 = watermarker.extract(data, plan);

e.isSuccess();  e.getData();  e.getConfidence();  e.getWatermarkType();
```

**黑盒须知**：
- 提取失败 ≠ 数据坏了——可能是 secret 不对、列集合不对、或数据被改得只剩不足票数；
- bit 列的超集提取要小心：把**从未嵌入过**的 bit 列加进提取计划，它们的"0 票"会稀释多数投票（simple 列的超集是安全的，痕迹探测对未嵌入列不投票）。

---

## 场景 F：数据库门面（TableData + ColumnPlan，ETL/持久化推荐）

```java
DatabaseWatermarker dbWm = new DatabaseWatermarker(new WatermarkConfig("my-secret"));
TableData chunk = ...; // 来自 CsvDataSource / 你实现的 DataSource / ETL 管道

// 决策链三步
TableAnalysis analysis = dbWm.analyze(chunk, "WM-2026");
//   analysis.getColumns()      → 逐列 ColumnAnalysis（同场景 B）
//   analysis.getGlobalDistinctVoters() → 跨列全局去重的联合投票者数（多列联合 bit 容量口径）
//   analysis.suggestPlan()     → 启发式建议：容量够→bit 类型；不够→simple；都不行→空
ColumnPlan plan = ColumnPlan.of(analysis.suggestPlan());   // 或按业务自行构造

DatabaseEmbedResult r = dbWm.embed(chunk, "WM-2026", plan);
TableData modified = r.getModifiedTable();    // ⚠️ 深拷贝语义：必须用它写回；输入 chunk 未被修改

// 写回（示例：只 UPDATE 被修改的列，缩小改动范围）
Map<String, Integer> byColumn = r.getCellsModifiedByColumn();  // {remark=1200, tag=100}
int rows = r.getModifiedRowCount();                            // 实际被改的行数（≠ getRowsModified()）

// 提取
DatabaseExtractResult e = dbWm.extract(modified, plan);
e.getPayload().orElse(null);     // Optional<String>
e.getConfidence();
```

`ColumnPlan` 的两种形态：
- `ColumnPlan.auto()` —— 等同于 `embed(chunk, payload)` 旧行为；
- `ColumnPlan.of(map)` —— 显式列计划；构造时校验（null/空 map、空列名、空策略列表、null 策略元素均抛 `IllegalArgumentException`），不可变。

**结果字段速查（DatabaseEmbedResult）**：

| 字段 | 含义 |
|---|---|
| `getModifiedTable()` | 修改后的数据（单块成功时非 null；**失败或跨批聚合时为 null**） |
| `getCellsModifiedByColumn()` | **新**：每列实际修改格数 |
| `getModifiedRowCount()` | **新**：实际被改动的行数 |
| `getRowsModified()` | 旧字段，语义=**处理过的行数**（含未修改行），保留兼容 |
| `getCellsModified()` | 修改格数总数（=按列之和） |
| `getInvolvedColumns()` | 涉及的列清单 |
| `getStrategyUsage()` | 每种策略的用量 |

---

## 场景 G：非表格数据（Values API，ADR-0001）

```java
Watermarker watermarker = new Watermarker(new WatermarkConfig("my-secret"));

// 任意值序列：JSON 数组元素、文档字符串、List<String>……
List<String> fields = Arrays.asList("张三", "李四", "王五", ...);
WatermarkResult<List<Object>> r = watermarker.embed(fields, "WM-2026");
WatermarkResult<String> e = watermarker.extract(r.getData());
```

无需列名；bit 槽位由每个值自身内容的稳定键决定，允许增删值、乱序（ADR-0002）。

---

## 场景 H：大表流式（WatermarkSession / 回调版）

**适用**：表大到不能整表进内存（dbmask / SchemaLoom / ETL 管道）。内存 O(批大小)：读一块、改一块、写一块。

### 接法 1：回调版（最省代码，推荐）

```java
DatabaseWatermarker dbWm = new DatabaseWatermarker(new WatermarkConfig("my-secret"));
ColumnPlan plan = ...;   // 场景 F 的三步决策链（analyze → 决策 → ColumnPlan）

// embed 负责「循环 + 关源」；回调里做写回
DatabaseEmbedResult total = dbWm.embed(source, "WM-2026", plan, (modifiedChunk, batch) -> {
    // modifiedChunk：本块修改后的数据，恒非 null，可直接写回
    // batch：本块统计；getInvolvedColumns() / getCellsModifiedByColumn() 可缩小 UPDATE SET 范围
    updater.updateById(modifiedChunk.getRows(), batch.getInvolvedColumns());
});

total.getChunksProcessed();    // 成功批数
total.getRowsModified();       // 处理过的行数（仅成功批的 rowCount 之和）
total.getCellsModified();      // 实际改动格数（跨批求和）
total.getModifiedTable();      // 恒为 null —— 数据已逐块交出，不再保留合并表
```

回调抛异常（如 DB 写失败）→ **中断循环**、`close()` 关源、异常原样抛给调用方。已回调的批视为已写回，需自行保证幂等或事务。

### 接法 2：显式会话（需要按批判断 / 记录失败 / 自己控制循环时）

```java
WatermarkSession session = dbWm.newEmbedSession("WM-2026", plan);   // plan 可为 null = auto
int batchNo = 0;

try (ChunkSource src = new MyJdbcChunkSource(conn, "orders", 2000)) {
    while (src.hasNext()) {
        DatabaseEmbedResult batch = session.feed(src.nextChunk());
        TableData modified = batch.getModifiedTable();
        batchNo++;
        if (modified == null) {          // 本批失败：无可用单元格 / 容量不足 / 载荷超长
            log.warn("batch#{} 未嵌入（{} 行），需单独处理", batchNo, batch.getRowsModified());
            continue;                    // 不抛异常，后续批照常继续
        }
        updater.updateById(modified.getRows(), batch.getInvolvedColumns());
    }
}

DatabaseEmbedResult total = session.finish();   // 幂等：二次调用返回同一份缓存
session.getBatchesFed();     // 喂入批数（含失败）
session.getFailedBatches();  // 失败批数
```

### 四条硬约束（javadoc 与测试名均已固化）

1. **每块独立嵌入**完整载荷 + 完整头部 → 与「整表一次性 `embed(TableData, …)`」**不等价**；
   它等价于「调用方自己逐批 embed 再聚合」。想一次成型请用单块 API（场景 F）。
2. **失败批**：`feed` 返回 failure 结果（`getModifiedTable() == null`）、不抛异常、不触发回调、
   **不计入聚合**，只累加 `getFailedBatches()`。
3. **状态机**：`finish()` 之后再 `feed` 抛 `IllegalStateException`；一个会话只服务一张表，**非线程安全**。
4. **深拷贝**：输入块不会被原地修改，写回必须用 `getModifiedTable()`。

**提取侧不变**（只读、无写回、无数据丢失问题），两种写法都可用：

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

**JDBC 接入提示**：`ChunkSource` 由调用方实现（库不提供生产实现，见 `ChunkSource` javadoc 的参考实现）。
若表里有 enum / 定长 CHAR / 数值 列不宜嵌入，用「列投影装饰器」包一层再交给 `embed`，
避免写回时污染不可嵌列——集成测试 `FilteringChunkSource` 即此模式。

---

## 附 1：容量速查（bit 模式）

- 槽总数 = 8（头部）+ (载荷字节+5)×8；**重复因子 R = 独立投票者数 ÷ 槽总数**，需 R ≥ minRepetition（默认 5）；
- "独立投票者"按内容去重：重复值只算 1 票；**跨列相同值也只算 1 票**（多列联合容量用 `countDistinctVoters(table, cols)` 或 `TableAnalysis.getGlobalDistinctVoters()`）；
- 数值列的键做末位量化——连续整数（如 10001/10002）会合并为 1 个投票者，实际容量比行数低；
- 失败消息会给出建议（当前最多支持 X 字节 / 改用 simple 模式）。

## 附 2：黑盒语义清单（Review 重点确认项）

1. **深拷贝**：所有 embed 都不改输入；写回必须用 `getData()` / `getModifiedTable()`；
2. **失败安全**：无匹配单元格、容量不足、载荷超长等一律返回 failure 结果（不抛异常、不改数据）；
3. **计划语义**：null=该列逐列自动；空列表=跳过；计划外列不受影响；混合 bit+simple 计划串行执行、任一路径失败则整体失败；
4. **统计口径**：`getModifiedRowCount()` 是真实改动行数；`getRowsModified()`（DB 层）是处理行数（历史语义）；
5. **老数据兼容**：新旧 API 嵌入的数据互相可提取（bit 槽位算法未变，有专项回归测试）；
6. **流式语义**：`WatermarkSession` / 回调版 = 逐批独立嵌入，每批嵌完整载荷+头部；失败批不入聚合；
   旧 `embed(ChunkSource, …)` 已删除，无兼容残留；
7. **已知限制**：simple 模式的标记位置依赖行号（块内删行后提取敏感）；bit 的 seed 用列下标（同一表请保持列序一致）——记录于 `docs/plans/` 已知限制节，本次未改动。
