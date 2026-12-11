# 已知缺陷台账：策略层 + database/io 层

> 迁移自 TODO.md（该文件已于 2026-11-30 删除）。
> 行号基线：2026-11-30 工作区（HEAD `ed5db31` + 列级 API 未提交改动之后）；策略类与 io 层
> 自 2026-09-28 起未改动，database 层行号按当日复核更新。修复前请以磁盘代码为准。

## 一、策略层缺陷（core/bit + core/simple，原 7 项【D5 经评估不做、已移出】+ 修复中新发现 D12，
已修 4 项 D1/D2/D3/D12，未修 3 项【D4 经评估不做、D7 已修 Chinese 部分】）

### D1. Numeric：科学计数法文本被静默改数 —— ✅ 已修复（2026-12-04）

- **位置**：`NumericWatermarkStrategy.getPrecision`（`indexOf('.')` + 小数部分长度）、
  `preserveType`（`String.format("%.Nf")` 回写）、`canWatermark`
- **现象**：`"1E3"` 无小数点 → precision=0 → 扰动后回写成 `"999"/"1001"`；
  `"1.5E2"` 的小数位数被算成 3（把 `5E2` 当成小数部分）→ 回写成 `"149.999"/"150.001"`
- **影响**：静默改值（非失败），调用方无感知；对金融/科学数据是正确性缺陷
- **同族**：`Double.parseDouble` 还接受 `"0x1p3"`（十六进制浮点）、`"1d"`/`"1f"`（类型后缀）、
  `".5"`、`"5."`；以及 `"007"`、`"+5"`、`"-0"`、`" 42 "` —— 写回都会变字符串形态
- **修复**（选"在 `canWatermark` 层拒绝"路线，而非给 `getPrecision` 加 `E/e` 分支）：
  - 新增 `public static boolean isWatermarkableNumericText(String)`：只放行**普通十进制**
    `-?(0|[1-9]\d*)(\.\d+)?`，且 `parseDouble` 结果有限、非负零；
    `canWatermark` 对 `Number` 与字符串统一走它（`Double.toString(1.0E7)` 就是 `"1.0E7"`，
    所以数值对象同样要过形态关）
  - 理由：写回路径是"按原值的小数位数重新格式化"，科学计数法的位数口径无法稳定表达
    （`"1E3"` 若要保形态就得把 1000 扰动成 2000，`"1.5E2"` 的指数还可能漂移），
    强行支持等于用更大的改值换形态；拒绝后这些值由调用方按文本承载，数值不被改写
  - `Watermarker.looksNumeric` 同步改为委托 `isWatermarkableNumericText`，
    保证"策略是否改这个值"与"稳定键是否按数值量化"永远同口径（否则嵌入/提取会错槽）
  - 顺带把放大溢出防护抽成 `scaleToLong(num, factor)`，`embed` 返回未嵌入、
    `extract` 返回 `-1`——修 D2 时只在 `embed` 做了这层，`extract` 仍会把
    `Math.round` 饱和后的奇偶性当成一票（该函数的上界在 D12 进一步收紧到 `2^53`）
- **代价（需知悉）**：`Double 1.0E7`、`BigDecimal("1E3")`、`"007"` 这类值不再被数值策略承载
  （之前要么改值、要么提取出的 bit 是垃圾）。若某列的数值全是科学计数法形态，
  该列容量归零 → 嵌入会以"可嵌入单元格不足"显式失败，而不是悄悄毁数据
- **副作用**：被拒绝的字符串会落到文本策略，Latin 同形字可能把 `"1E3"` 的 `E` 换成西里尔 `Е`
  （字符级改写、肉眼不可见，按字节比较则不同）——这属 D4 的既有问题，与"改数值"性质不同；
  不接受文本策略改写的调用方应显式限定列与策略
- **回归测试**：`NumericWatermarkStrategyTest`（`testCanWatermarkRejectsNonPlainDecimalNotation` /
  `testNonPlainDecimalValueIsNeverModified` / `testPlainDecimalWriteBackKeepsNotation`）、
  `WatermarkerValuesApiTest#testCanWatermarkListTreatsExponentTextAsText`；全量 252/252 通过

### D2. Numeric：NaN / Infinity 可通过 canWatermark，嵌入后值被改坏 —— ✅ 已修复（2026-12-04）

- **位置**：`canWatermark`（原 L39-52，仅 `Double.parseDouble` 成功即 true，`Math.round(NaN)=0`）
- **现象**：`NaN`/`Infinity` 被当作数值嵌入，`toDouble` 转换后值被改写
- **修复**（`NumericWatermarkStrategy`）：
  - `canWatermark` 对 `Number` 走 `Double.isFinite(doubleValue())`，对文本走
    `isWatermarkableNumericText(String)`（同一口径，供 `Watermarker` 复用；该谓词在 D1
    修复时进一步收窄为"普通十进制"，见上）；
    `NaN`／`±Infinity`／文本 `"NaN"`、`"Infinity"`、`"-Infinity"` 全部返回 false
  - `extract` 改为 `if (!canWatermark(value)) return -1`：非有限值不再经 `Math.round(NaN)=0`
    投出一票假的 bit 0，也顺带让 `extract("abc")` 不再抛 `NumberFormatException`
  - `embed` 增补同类收口：放大后的 `num * factor` 若溢出 long，`Math.round` 会饱和成
    `Long.MAX_VALUE` → 返回「未嵌入 + 原值」（该防护在修 D1 时抽成 `scaleToLong`，
    `extract` 也随之返回 -1，见 D1）
  - `Watermarker.looksNumeric` 改为委托同一谓词，保持"策略判定 / 稳定键量化"
    口径一致（原实现独立 `parseDouble`，注释声称一致实则已分叉）
- **回归测试**：`NumericWatermarkStrategyTest`（`testCanWatermarkRejectsNonFinite` /
  `testNonFiniteValueIsNeverModified`）、
  `WatermarkerValuesApiTest#testCanWatermarkListRejectsNonFiniteNumbers`；全量 248/248 通过
- **后续**：D1 修复时把该谓词进一步收窄到"普通十进制"，科学计数法与 `"0x1p3"`、`"1d"`
  等形态也一并不再承载（见 D1）

### D3. Chinese：零宽字符清理破坏 emoji ZWJ 组合序列 —— ✅ 已修复（2026-12-07）

- **位置（修复前）**：`ChineseTextWatermarkStrategy.removeZeroWidthChars`（L104-113）、
  `InvisiblePaddingStrategy.removeZeroWidthChars`（L144-153）、`Watermarker.stripZeroWidth`（L1420-1427）
  —— 三处都按 `U+200B..U+200F` 整段剥离
- **现象（实测）**：`👨‍👩‍👧`（U+1F468 ZWJ U+1F469 ZWJ U+1F467）嵌入后 ZWJ 全被剥掉，
  组合序列拆成三个独立 emoji；希伯来文尾部的 RLM（U+200F）同样被抹掉
- **台账修正**：原记录说 `InvisiblePadding.extract` 遇原值真实 ZWJ 会“截出乱码”——
  实测是循环在首个 ZWJ 处 `break`、`bits` 为空 → **返回 null（整格弃票）**，不是乱码
- **修复**（三条一起改，缺一即退化）：
  1. **载体归属**：Chinese 只插入并只清除 `U+200B`/`U+200C`；`U+200D`(ZWJ)、`U+200E/U+200F`(双向标记)
     一律视为正文保留
  2. **InvisiblePadding 只认末尾结构**：新增 `public static String stripTrailingPayload(String)`，
     只剥离串尾的 `(ZWSP|ZWNJ){8k} + ZWJ`（可多层）；`embed` 预清理与 `canWatermark` 都用它
  3. **提取锚定后缀**：`InvisiblePadding.extract` 改为「从后往前找终止符 ZWJ、回退收集 200B/200C、
     要求 8 的倍数」，不再从“第一个零宽字符”起收集
- **关键耦合（不一起改就坏）**：若只做第 1 步，原值 ZWJ 保留后旧 `extract` 会在首个 ZWJ 处 break →
  载荷读不出（实测 `原值ZWJ保留 → null`）。所以第 3 步是第 1 步的前提
- **连带修 D7（同一代码路径）**：`ChineseTextWatermarkStrategy` 的插入位改按 code point 计算，
  并跳过 ZWJ 相邻位、变体选择符（U+FE00–FE0F）、肤色修饰符（U+1F3FB–1F3FF）、标签字符（U+E0020–E007F）、
  键帽（U+20E3）、组合附加符、旗帜的两个区域指示符之间。修复前 `Math.abs(hash) % cleaned.length()`
  按 UTF-16 码元取位：3 个 emoji 的串在 20 个 seed 里 **18 次产生孤立代理项**；修复后 0 次
- **`Watermarker.stripZeroWidth`（稳定键去痕）同步**：先剥末尾 padding run、再剥剩余 200B/200C，
  ZWJ 与双向标记保留。若先删 200B/200C，末尾只剩 ZWJ，结构认不出来 → 稳定键残留终止符 → 位槽漂移
- **兼容性**：**无数据格式变更**。旧数据（bit 档单个载体 / simple 档末尾载荷）照读，
  重埋幂等（`stripTrailingPayload` 可多层剥离）
- **残余（已写入 javadoc）**：真实文本里的 ZWNJ（波斯语、天城文用它表意）与 bit 1 载体
  无法区分，仍会被当旧水印清掉 → Chinese 策略仅面向中日韩文本，此类列勿选入承载列。
  未做「必须含 CJK 才可嵌入」的收窄：那会让旧版嵌在非 CJK 文本上的数据提取路由失效
- **回归测试**：`ChineseTextWatermarkStrategyTest`（`testEmojiZwjSequenceSurvivesEmbedding` /
  `testNoLoneSurrogateProduced` / `testBidiMarksAndZwjAreNotStripped`）、
  新增 `InvisiblePaddingStrategyTest`（6 例：emoji 保留 / 后缀锚定 / 重埋幂等 / 纯正文不误判 /
  只有载荷不可嵌入）、新增 `WatermarkerZeroWidthTraceTest`（602 行表级 round-trip，
  同时验证数据不变形与稳定键一致）；全量 **262/262 通过、0 跳过**（含 3 个真实 MySQL 集成用例）

> 原 D5「InvisiblePadding 缺长度预检 → 短 VARCHAR 列溢出」**经评估不做，已移出台账**：
> 触发条件是「单元格长度已贴近列上限」，属少数值；调用方确保目标列有余量即可，
> 引入列元数据通道的成本与收益不成比例。`InvisiblePaddingStrategy` 的 javadoc 已声明
> 该策略会追加 `8×payload字节+1` 个字符。

### D4. Latin：同形字归一化会改写真实的西里尔文本 —— ⏸ 经评估不做（2026-12-07）

- **位置**：`stripHomoglyphs`（L178-187）、embed bit0 分支（L104-105）
- **现象**：数据原本就是俄语/乌克兰语等西里尔文本时，嵌入过程把西里尔字母替换为 ASCII
  → **语义被破坏**（这是改数据不是加水印）；`Watermarker.stableKey` 复用该方法，
  提取侧同样受影响
- **核实（2026-12-07 实测，比原记录更严重）**：`Latin.extract` 命中映射表里的西里尔字符就
  **无条件返回 1**（不看 `canWatermark`）→ 纯西里尔列每格都投 1（实测 3000/3000）；
  后果不止「提取侧受影响」：中文列正常嵌水印（conf 100%），只要提取 plan 里混进一列
  Latin 可命中的混合文本（如 `Moscow офис 1`），**整次提取直接失败**
  （“无法还原有效的水印载荷”），已端到端复现
- **为什么不简单收紧 canWatermark**：`canWatermark` 是嵌入侧谓词，却被提取侧
  `findBitStrategy` 复用。若收紧为“拒绝含同形字的值”，则已嵌入 bit1 的值（必含同形字）
  在提取时不再命中该策略——自毁。修 D4 必须让 bit 档提取也改成痕迹探测，且 extract
  本身能区分“真西里尔”与“被替换的 ASCII”
- **处置**：**经用户评估不做**——本项目数据无西里尔文场景，投入产出不成比例。
  若将来出现西里尔/多语种数据：推荐把 bit 从“整串有无同形字”改成“指定位点上的字符是否被替换”
  （替换等长，位点可由 secret+seed+长度在两端复算），并把 canWatermark 收紧为
  “不含任何西里尔”，同时提取侧路由改痕迹短路；**不要**只收紧 canWatermark

### D6. SuffixMarker：假阳性与边界缺陷

- **位置**：`canWatermark`（L43-50，任意非空字符串 true）+ `extract`（L69-83，
  `indexOf("[::")`）；`removeMarker`（L128-137，只删第一处）；`computeInsertPosition`
  （L101-111，`Math.abs(hash) % (len+1)`，`h == Long.MIN_VALUE` 时 abs 仍为负）；
  L65 `substring(insertPos)` 可能拆开代理对
- **现象**：数据本身含 `[::...::]` 时误判为已嵌水印（假阳性）；payload 含 `]` 时提取提前截断
- **修复方向**：payload 编码转义（如 base64）；插入位置用 `Math.floorMod`；插入点按
  code point 边界对齐

### D7. 全策略：UTF-16 代理对可被从中间拆开 —— 🟡 Chinese 已修（2026-12-07，随 D3）

- **位置**：全 core 包 `codePoint`/`Surrogate` 零命中（2026-11-30 全库扫描确认）；
  涉及 `Chinese` 插入位、`SuffixMarker` 插入位与 substring、`InvisiblePadding` 末尾追加
- **现象**：插入/截断位置基于 `String.length()`（UTF-16 码元），落在代理对中间会产出
  孤代理项 → 字符损坏
- **已修**：`ChineseTextWatermarkStrategy` 插入位改按 code point 偏移、落在字符簇边界
  （实测 20 个 seed 的孤立代理项由 18 个降为 0，见 D3）
- **未修**：`SuffixMarkerStrategy` 的插入位与 `substring` 仍按码元计算（`InvisiblePadding`
  只在末尾追加，不受此影响）

### D12. Numeric：≥ 2^53 的数值"报成功但写不进去"，且先被 double 挪值 —— ✅ 已修复（2026-12-04，修复 D1 时实测发现）

- **位置**：`embed`／`extract` 的 `Math.round(num * factor)` 链路（`toDouble` 之后的全部算术）
- **现象**（实测）：
  - `9007199254740993L`（2^53+1）嵌入 bit1 → 输出仍是 `…992`，`extract` 读回 0：
    **bit 写不进去却报 `isEmbedded=true`**
  - 雪花 ID `1500000000000000123L` → `doubleValue()` 先落到 `…128`，parity 调整再被舍入掉 →
    **原 ID 被改成邻近值**，且 bit0/bit1 输出完全相同
  - 根因：double 在 2^53 之后整数间距 ≥ 2，±1 的扰动不可表示；再往上还会让 `Math.round`
    饱和成 `Long.MAX_VALUE`
- **影响**：bigint 主键/雪花 ID 列（常见）会被静默改值，水印则完全写不进去
- **修复**：`scaleToLong` 的上界由 `Long.MAX_VALUE` 收紧到 `2^53`（`MAX_EXACT_INTEGRAL`），
  超界返回 `null` → `embed` 未嵌入、`extract` 无票；`canWatermark` 也调用同一判定，
  保证容量分析不再把这些单元格算作可承载
- **验证**：表级实测 500 行（`id` 为雪花 ID、`amount` 为 `BigDecimal("12345.67")`、
  `name` 为中文）→ id 改动 0 行（修复前会整列挪值）、amount 正常扰动到 `12345.66`、
  `extract` 取回 `WM` 置信度 100%
- **回归测试**：`NumericWatermarkStrategyTest#testValueBeyondDoubleExactIntegerRangeIsRejected`
  （含 2^53-1 的正向边界）；全量 252/252 通过
- **代价**：≥ 2^53 的数值列不再承载水印（该列容量归零，嵌入会显式失败）

## 二、database / io 层缺陷（共 4 项，已修 4 项 D8/D9/D10/D11 / 未修 0 项）

### D10. CsvDataSource：读写不对称 —— ✅ 已修复（2026-12-10）

- **位置**：`tryParseNumber`（读侧数值化）、`parseCsvLine`（每字段 trim + 逐行 readLine）、
  `writeTable`（`val.toString()` 无还原、空表抛异常）、`readTable` 的 WHERE 只打警告
- **实测现象**（修复前，探针取证）：读 `0001` 得整数 1、`1.00` 得 1.0、`" 张三 "` 得 `张三`、
  `+42`→42、`1.5E3`→1500.0、`1.23456789012345678` 被 double 截断；带换行的字段**一行拆成两行**
  且后续列全部错位；**仅含空格的行被整行丢弃**（行数变少；⚠️ 这条原台账未记，实测发现）
- **修复**：
  1. 解析从「按物理行」改为**按 RFC 4180 记录**逐字符状态机（`parseRecords`）：
     引号内逗号/换行/`""` 转义均正确还原，字段内换行不再拆行，CRLF/LF 都支持
  2. **不做 trim**：字段原样保留（含引号内首尾空格）；写侧对首尾空白字段补引号
  3. **数值仅在无损时转换**：判据 `String.valueOf(parsed).equals(原文)` —— `007`/`1.00`/
     `+42`/`1.5E3`/超精度长小数一律保持 String；`123`→Integer、`9999999999`→Long、
     `4.5`→Double 仍照旧（它们的 toString 与原文一致）
  4. 空行判据由 `line.trim().isEmpty()` 改为「无任何字段内容」：仅含空格的字段不再被吞
  5. 写侧：`null` 数据仍拒绝；**「有列无行」改为允许**（只落表头，读回 0 行）；
     仅「无列定义」才抛 `IllegalArgumentException`（否则写出空文件读回 0 列，属于静默失真）
  6. WHERE 由「stderr 警告 + 返回全表」改为**抛 `UnsupportedOperationException`**：
     静默返回全表会被调用方当成"已过滤"，属静默错误
  7. `createTableLike` 只解析首条记录（不再整表读入），语义仍为「只建表头、不复制数据」——
     对 CSV 而言表头就是结构定义，该项**不算缺陷**，仅补 javadoc 说明
- **兼容性**：`CsvDataSource` 在正式代码中零引用（仅测试使用），无外部调用方受影响。
  行数/列名/引号转义/BOM 的既有断言全部保留
- **测试**：`CsvDataSourceTest` 22 个用例（原 16 + 新增 7 − 合并 2）：往返逐字一致（11 组样例）、
  外部原始文件不被改写、空格行不丢、跨行字段仍是一行、CRLF、无列写拒绝、有列无行可写、
  WHERE 抛异常。全量 **278 通过 / 0 跳过**
- **行为变化（有意）**：`readTable(name, where)` 从返回全表变为抛异常；写空行表从抛异常变为允许

### D8. DatabaseEmbedResult：缺 success 字段 → 分块失败被静默聚合 —— ✅ 已修复（2026-12-08）

- **位置**：字段清单（原无 success/失败标记）；`fromCore` 对 core 软失败仍产出「正常」结果；
  `aggregate` 对所有 partial 无条件求和；`WatermarkSession.finish()` 调 `aggregateEmbed` 时不带失败数
- **现象**：某块嵌入失败（如容量不足）时，聚合结果仍是 success 形态，失败块无任何标记。
  `WatermarkSession` 内部有 `getFailedBatches()`，但一次式 `embed(ChunkSource, ...)` 只返回
  `finish()` 的聚合结果，调用方拿不到会话 → **失败批数在返回路径上彻底丢失**
- **修复**：
  - `DatabaseEmbedResult` 新增 `failedChunks` 字段 + `getFailedChunks()` / `hasFailures()`；
    单块 `fromCore` 以「`modifiedTable == null`」为判据记 1 个失败批
  - `aggregate(List)` 汇总各 partial 的 `failedChunks`；新增包内
    `aggregate(List, int skippedFailedChunks)` 承接「根本没进 partials 的失败批」
  - `WatermarkSession.finish()` 改为 `aggregate(partials, failedBatches)`，聚合结果与
    `getFailedBatches()` 口径一致 → 一次式 `embed(ChunkSource, ...)` 也能看出漏嵌
- **兼容**：旧字段语义未动（`chunksProcessed` / `rowsModified` 仍只统计成功批；
  单块失败时 `chunksProcessed` 仍为 1），仅新增字段与 getter
- **测试**：`DatabaseEmbedResultTest` +4（失败单块标记、跨 partial 求和、skipped 计数、空列表带失败数）、
  `WatermarkSessionTest` +1（全部批失败仍报失败数）、`DatabaseWatermarkerTest` +1（多块中 1 块失败可见）

### D9. DatabaseWatermarker：close() 异常在 partials 非空时被静默吞掉 —— ✅ 已修复（2026-12-08）

- **位置**：embed 路径、extract 路径的 `finally { try { source.close(); } catch (Exception closeEx) {
  if (batchesFed == 0 / partials.isEmpty()) throw closeEx; } }`
- **实际缺陷**（比「无日志」更严重，原条目低估）：
  1. 正常读完所有块后 close 失败 → **静默吞掉**，调用方拿到「成功」，连接/游标泄漏无任何记录
  2. 第一块就抛异常（批数为 0）→ `throw closeEx` 会**顶替正在传播的主异常**，报错指向「关闭失败」
  3. 中途抛异常且 close 也失败 → 主异常保留，但 close 异常完全消失（未挂 suppressed）
  - 根因：用「已读几批」这个状态去猜「有没有主异常」，两个方向都会判错
- **修复**：抽出 `closeSource(source, primary)`：
  - `primary != null` → `primary.addSuppressed(closeEx)`，主异常照常抛出
  - `primary == null` → close 异常直接上抛，不再静默
  - 调用点改为 `catch (Exception|Error) → closeSource(source, e); throw e;` + 正常路径 `closeSource(source, null)`
- **兼容**：`hasNext`/`nextChunk` 的硬异常仍原样透传；仅改变 close 异常的处置方式
- **行为变化（有意）**：读完数据但 close 失败时，方法会抛异常而不是返回成功结果
- **测试**：`DatabaseWatermarkerTest` +4（embed/extract 各覆盖「成功后 close 失败上抛」
  与「主异常不被顶替、close 挂 suppressed」）

### D11. JdbcDataSource：表名/列名/WHERE 标识符拼接（SQL 注入面）—— ✅ 已消除（2026-12-04）

- **位置**：原 `src/main/.../io/JdbcDataSource.java` L49/51（`SELECT * FROM \` + tableName + \` WHERE ...`）、
  L109（INSERT 列清单）、L141-142（`CREATE TABLE AS SELECT`）
- **现象**：仅值走 `?` 参数化，标识符与 `whereClause` 直接拼接；调用方传入不可信表名/WHERE 即注入
- **处置**：该类在正式代码中**零引用**（只有自己的单测用），已整体移到测试源集
  （`src/test/java/.../io/JdbcDataSource.java`），不随发布产物提供 → 对外不再暴露拼接入口，
  本条作为「API 面缺陷」关闭。测试 fixture 仍保留原写法，仅接受测试内的常量标识符，
  javadoc 已注明「不得用于生产」
- **连带**：`io.DataSource` 契约保留（`CsvDataSource` 仍实现它），README 的 io 包结构与
  JDBC 用法段落已同步改为「实现 `DataSource` / `ChunkSource`，仓库不带内置 JDBC 实现」
- **曾一并记录的子项**：「MySQL 专属表选项（`ENGINE=InnoDB …`）非 MySQL 库会语法错误」已过时——
  `writeTable` 中的该片段早已被 `if (isMySql())` 守卫（原 L99）


## 迁移说明

- 原 TODO.md 的 §一（文档同步收尾）、§二（P0，已修复）、§五（测试补强）、§六（nonce 清理）、
  §七（历史备忘）未迁移：§二已完成，其余项在删除时一并舍弃——如需保留请从 git 历史
  （725eeb0）找回。
- 原 §四 的「chunkSize 参数无校验」**已过时未迁移**：`WatermarkConfig`（L63-65）与
  `JdbcChunkSource`（L47）早已有 `chunkSize < 1` 校验。
