# 已知缺陷台账：策略层 + database/io 层

> 迁移自 TODO.md（该文件已于 2026-11-30 删除）。
> 行号基线：2026-11-30 工作区（HEAD `ed5db31` + 列级 API 未提交改动之后）；策略类与 io 层
> 自 2026-09-28 起未改动，database 层行号按当日复核更新。修复前请以磁盘代码为准。

## 一、策略层缺陷（core/bit + core/simple，共 7 项，已修 1 项 / 未修 6 项）

### D1. Numeric：科学计数法文本被静默改数

- **位置**：`NumericWatermarkStrategy.getPrecision`（L117-126，`indexOf('.')` + 小数部分长度）、
  `preserveType`（L148-153，`String.format("%.Nf")` 回写）
- **现象**：`"1E3"` 无小数点 → precision=0 → 嵌入扰动后回写成 `"1000"`；`"1.5E2"` → 按
  `1.5` 两位小数格式化，指数部分丢失
- **影响**：静默改值（非失败），调用方无感知；对金融/科学数据是正确性缺陷
- **修复方向**：`getPrecision` 增加 `E/e` 分支与 `BigDecimal` 原值解析；`preserveType`
  保留科学计数法形态或在 `canWatermark` 层拒绝科学计数法输入
- **同族**：`Double.parseDouble` 还接受 `"0x1p3"`（十六进制浮点）、`"1d"`/`"1f"`（类型后缀），
  同样会被 `preserveType` 重写成普通十进制 —— 修 D1 时一并处理

### D2. Numeric：NaN / Infinity 可通过 canWatermark，嵌入后值被改坏 —— ✅ 已修复（2026-12-04）

- **位置**：`canWatermark`（原 L39-52，仅 `Double.parseDouble` 成功即 true，`Math.round(NaN)=0`）
- **现象**：`NaN`/`Infinity` 被当作数值嵌入，`toDouble` 转换后值被改写
- **修复**（`NumericWatermarkStrategy`）：
  - `canWatermark` 对 `Number` 走 `Double.isFinite(doubleValue())`，对文本走新增的
    `public static boolean isFiniteNumericText(String)`（同一口径，供 `Watermarker` 复用）；
    `NaN`／`±Infinity`／文本 `"NaN"`、`"Infinity"`、`"-Infinity"` 全部返回 false
  - `extract` 改为 `if (!canWatermark(value)) return -1`：非有限值不再经 `Math.round(NaN)=0`
    投出一票假的 bit 0，也顺带让 `extract("abc")` 不再抛 `NumberFormatException`
  - `embed` 增补同类收口：放大后的 `num * factor` 若溢出 long（精度极高的极大值，
    如 `Double.MAX_VALUE`／`"1.7976931348623157E308"`），`Math.round` 会饱和成
    `Long.MAX_VALUE` → 同样返回「未嵌入 + 原值」
  - `Watermarker.looksNumeric` 改为委托 `isFiniteNumericText`，保持"策略判定 / 稳定键量化"
    口径一致（原实现独立 `parseDouble`，注释声称一致实则已分叉）
- **回归测试**：`NumericWatermarkStrategyTest`（`testCanWatermarkRejectsNonFinite` /
  `testNonFiniteValueIsNeverModified` / `testOverflowingScaleIsReportedAsNotEmbedded`）、
  `WatermarkerValuesApiTest#testCanWatermarkListRejectsNonFiniteNumbers`；全量 248/248 通过
- **未覆盖**：`"1E3"`／`"1.5E2"` 这类科学计数法文本仍会被改写（属 D1，未修）；
  另注：`Double.parseDouble` 还接受 `"0x1p3"`、`"1d"` 等形态，`preserveType` 会把它们
  格式化成普通十进制——同属 D1 家族，未修

### D3. Chinese：零宽字符清理破坏 emoji ZWJ 组合序列

- **位置**：`removeZeroWidthChars`（L104-113，无条件剥离 U+200B..U+200F，其中 U+200D 是 emoji ZWJ）
- **现象**：👨‍👩‍👧 等组合 emoji 的 ZWJ 被剥掉 → emoji 拆散；同类逻辑在
  `InvisiblePaddingStrategy`（L137-146）与 `Watermarker.stripZeroWidth` 同样存在
- **修复方向**：剥离时跳过 U+200D，或仅在「两个非 ZWJ 字符之间」认定位槽

### D4. Latin：同形字归一化会改写真实的西里尔文本

- **位置**：`stripHomoglyphs`（L178-187）、embed bit0 分支（L104-105）
- **现象**：数据原本就是俄语/乌克兰语等西里尔文本时，嵌入过程把西里尔字母替换为 ASCII
  → **语义被破坏**（这是改数据不是加水印）；`Watermarker.stableKey` 复用该方法，
  提取侧同样受影响
- **修复方向**：嵌入前检测整列语言环境（如西里尔占比高则 Latin 不可用），或改用
  不可见字符方案；至少在 javadoc 声明该策略只适用于拉丁语系数据

### D5. InvisiblePadding：缺长度预检 → 短 VARCHAR 列溢出

- **位置**：`embed`（L62-84，追加「UTF-8 字节数 × 8 + 1」个零宽字符，无列长校验）
- **现象**：payload "WM2026"（6 字节）→ 追加 49 字符；写 MySQL 短 VARCHAR 抛
  `Data truncation`（集成测试已用 filter 规避）
- **修复方向**：embed 增加「原值长度 + 膨胀量 ≤ 列声明长度」预检（需调用方传入列元数据），
  超限则该格跳过或整体失败；extract 侧（L87-132）「从第一个零宽字符起收集」对原文中间
  含真实 ZWJ 的值会截断出乱码，可一并加固

### D6. SuffixMarker：假阳性与边界缺陷

- **位置**：`canWatermark`（L43-50，任意非空字符串 true）+ `extract`（L69-83，
  `indexOf("[::")`）；`removeMarker`（L128-137，只删第一处）；`computeInsertPosition`
  （L101-111，`Math.abs(hash) % (len+1)`，`h == Long.MIN_VALUE` 时 abs 仍为负）；
  L65 `substring(insertPos)` 可能拆开代理对
- **现象**：数据本身含 `[::...::]` 时误判为已嵌水印（假阳性）；payload 含 `]` 时提取提前截断
- **修复方向**：payload 编码转义（如 base64）；插入位置用 `Math.floorMod`；插入点按
  code point 边界对齐

### D7. 全策略：UTF-16 代理对可被从中间拆开

- **位置**：全 core 包 `codePoint`/`Surrogate` 零命中（2026-11-30 全库扫描确认）；
  涉及 `Chinese` 插入位、`SuffixMarker` 插入位与 substring、`InvisiblePadding` 末尾追加
- **现象**：插入/截断位置基于 `String.length()`（UTF-16 码元），落在代理对中间会产出
  孤代理项 → 字符损坏
- **修复方向**：所有按位置操作改用 `codePointAt`/`offsetByCodePoints` 口径

## 二、database / io 层缺陷（共 4 项，均未修）

### D8. DatabaseEmbedResult：缺 success 字段 → 分块失败被静默聚合

- **位置**：字段清单 L37-47（chunksProcessed / rowsModified / cellsModified / involvedColumns /
  strategyUsage / modifiedTable / cellsModifiedByColumn / modifiedRowCount，无 success/失败标记）；
  `fromCore`（L209、L225 两个重载）对 core 软失败仍产出「正常」结果；
  `aggregate`（L165）对所有 partial 无条件求和
- **现象**：某块嵌入失败（如容量不足）时，聚合结果仍是 success 形态，失败块无任何标记
- **注意**：`DatabaseEmbedResultTest.java:89-99` 已固化该语义——修复时需同步改测试
  （新增字段/方法，不要改 `getRowsModified()` 旧语义，它被多处断言锁定）
- **修复方向**：新增 `failedChunks` 计数或 per-chunk 状态列表，`aggregate` 汇总暴露

### D9. DatabaseWatermarker：close() 异常在 partials 非空时被静默吞掉

- **位置**：embed 路径 L334-340、extract 路径 L375-380
  （`catch (Exception closeEx) { if (partials.isEmpty()) throw closeEx; }`）
- **现象**：`nextChunk` 中途抛异常后，`source.close()` 的清理异常被吞，资源泄漏无日志
- **注意**：`hasNext`/`nextChunk` 的硬异常是**透传**的，不要改错地方；此处是有意设计
  （不掩盖主异常），缺陷仅在「吞掉且无任何记录」
- **修复方向**：吞掉时至少 `closeEx.addSuppressed(mainEx)` 或打日志

### D10. CsvDataSource：读写不对称（8 条，未修）

- 读侧 `tryParseNumber`（L206-222）把 `"007"` 解析成 Integer 7，写侧 `val.toString()`
  无还原 → **round-trip 改值**
- 读侧 `parseCsvLine` 每字段 `trim()`（L174、L181），写侧不 trim → 前后空格丢失
- 读侧不支持 WHERE 只打警告（L75-78）；写侧支持 → 口径不一致
- 读侧空文件返回空 TableData，写侧空表抛异常（L85-87）
- `createTableLike`（L117-127）只写表头不复制数据，与同名语义不符
- 字段内换行：读侧逐行读会拆散，写侧加引号 → 不对称
- 已对称、勿动的部分：BOM 处理与 `""` 转义（已实现）

### D11. JdbcDataSource：表名/列名/WHERE 标识符拼接（SQL 注入面）

- **位置**：L49/51（`SELECT * FROM \` + tableName + \` WHERE ...`）、L109（INSERT 列清单）、
  L141-142（`CREATE TABLE AS SELECT`）
- **现象**：仅值走 `?` 参数化，标识符直接拼接；调用方传入不可信表名/WHERE 即注入
- **修复方向**：标识符白名单校验（正则 `^[A-Za-z0-9_]+$`）+ 反引号包裹前校验；
  或要求调用方保证来源（javadoc 声明 + 运行时校验双保险）
- 另有 MySQL 专属表选项（L99-101 附近），非 MySQL 库会语法错误

## 迁移说明

- 原 TODO.md 的 §一（文档同步收尾）、§二（P0，已修复）、§五（测试补强）、§六（nonce 清理）、
  §七（历史备忘）未迁移：§二已完成，其余项在删除时一并舍弃——如需保留请从 git 历史
  （725eeb0）找回。
- 原 §四 的「chunkSize 参数无校验」**已过时未迁移**：`WatermarkConfig`（L63-65）与
  `JdbcChunkSource`（L47）早已有 `chunkSize < 1` 校验。
