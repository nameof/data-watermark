package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.ColumnAnalysis;
import io.github.nameof.watermark.core.WatermarkConfig;
import io.github.nameof.watermark.core.WatermarkResult;
import io.github.nameof.watermark.core.WatermarkType;
import io.github.nameof.watermark.core.Watermarker;
import io.github.nameof.watermark.io.TableData;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 数据库水印的薄适配器。本类对底层数据源（JDBC / CSV / 内存 / 任意）零知识，
 * 仅负责把 {@link TableData} 或 {@link ChunkSource} 提供的数据分块委托给
 * {@link Watermarker} 水印核心，并聚合跨块统计结果。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li><b>单块 API</b>：把单块 {@link TableData} 委托给核心，记录本次统计</li>
 *   <li><b>流式 API</b>：{@link WatermarkSession} 逐批喂入、逐批取回可写回的数据；
 *       回调版 {@code embed(source, payload, plan, callback)} 是它的语法糖</li>
 *   <li><b>提取 API</b>：按 {@link ChunkSource} 顺序读取多块，跨块多数投票</li>
 *   <li><b>写回</b>：<b>不负责</b>。core 嵌入为<b>深拷贝语义</b>（输入数据不会被修改），
 *       单块结果通过 {@link DatabaseEmbedResult#getModifiedTable()} 获取修改后的数据，
 *       写回由调用方自行负责（UPDATE / 文件重写 / 不写回等）</li>
 *   <li><b>数据库连接</b>：<b>不管理</b>。连接生命周期由调用方控制</li>
 * </ul>
 *
 * <h2>典型用法</h2>
 * <pre>{@code
 * // 1. 单块嵌入（列级决策链：分析 → 决策 → 执行）
 * TableData chunk = ...; // 从 JDBC / CSV / 内存获取
 * DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig("secret"));
 * TableAnalysis analysis = wm.analyze(chunk, "my-payload");
 * ColumnPlan plan = ColumnPlan.of(analysis.suggestPlan());
 * DatabaseEmbedResult result = wm.embed(chunk, "my-payload", plan);
 * TableData modified = result.getModifiedTable(); // 深拷贝语义：用返回值写回，输入未被修改
 * // 调用方自己 UPDATE 回 DB（可用 result.getCellsModifiedByColumn() 缩小 SET 列范围）
 *
 * // 2. 大表流式嵌入（内存 O(批大小)：读一块、改一块、写一块）
 * try (ChunkSource src = new MyJdbcChunkSource(conn, "orders", 2000)) {
 *     DatabaseEmbedResult total = wm.embed(src, "my-payload", plan, (modified, batch) ->
 *         writeBack(modified, batch.getCellsModifiedByColumn()));  // 每块立即写回
 *     log.info("改 {} 行 / {} 单元", total.getModifiedRowCount(), total.getCellsModified());
 * }
 * // 等价写法：WatermarkSession s = wm.newEmbedSession("my-payload", plan);
 * //           while (src.hasNext()) { ... s.feed(src.nextChunk()); ... } s.finish();
 *
 * // 3. 全表提取（多数投票）
 * try (ChunkSource src = new MyJdbcChunkSource(conn, "orders", 2000)) {
 *     DatabaseExtractResult r = wm.extract(src);
 *     r.getPayload().ifPresent(p -> log.info("载荷: {}", p));
 * }
 * }</pre>
 *
 * @author chengpan
 */
public final class DatabaseWatermarker {

    private final Watermarker core;

    /**
     * 用 {@link WatermarkConfig} 构造，内部创建一个默认策略配置的 {@link Watermarker}。
     */
    public DatabaseWatermarker(WatermarkConfig config) {
        this(new Watermarker(Objects.requireNonNull(config, "config")));
    }

    /**
     * 直接复用调用方提供的 {@link Watermarker} 实例。
     * 适用于调用方已有自定义策略配置的复杂场景。
     */
    public DatabaseWatermarker(Watermarker core) {
        this.core = Objects.requireNonNull(core, "core");
    }

    // ============================================================
    // 单块 API（直接委托）
    // ============================================================

    /**
     * 对单块 {@link TableData} 进行水印嵌入。自动选择策略。
     *
     * <p><b>输入 {@code chunk} 不会被原地修改</b>（core 层 embed 内部深拷贝）。
     * 调用方应使用返回结果中的 {@link DatabaseEmbedResult#getModifiedTable()} 获取
     * 水印修改后的数据，再走自己的写回逻辑（UPDATE / 文件重写 / 任意）。
     *
     * @param chunk   待嵌入的数据块；列名与行内容必须齐全
     * @param payload 水印载荷字符串
     * @return 本次嵌入的统计结果（含 {@code modifiedTable} 用于写回）
     */
    public DatabaseEmbedResult embed(TableData chunk, String payload) {
        return embed(chunk, payload, (List<WatermarkType>) null);
    }

    /**
     * 对单块 {@link TableData} 进行水印嵌入，使用指定策略。
     *
     * <p>传入 {@code null} 或空列表等同于 {@link #embed(TableData, String)} 的自动策略。
     *
     * <p><b>输入 {@code chunk} 不会被原地修改</b>（core 层 embed 内部深拷贝 Map）。
     * 调用方应使用返回结果中的 {@link DatabaseEmbedResult#getModifiedTable()} 获取
     * 水印修改后的数据，再走自己的写回逻辑（UPDATE / 文件重写 / 任意）。
     *
     * @param chunk     待嵌入的数据块
     * @param payload   水印载荷字符串
     * @param strategies 水印策略列表；{@code null}/空表示自动选择
     * @return 本次嵌入的统计结果（含 {@code modifiedTable} 用于写回）
     */
    public DatabaseEmbedResult embed(TableData chunk, String payload, List<WatermarkType> strategies) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(payload, "payload");

        List<String> columns = chunk.getColumnNames();
        List<Map<String, Object>> originalRows = chunk.getRows();
        List<Map<String, Object>> rows = new ArrayList<>(originalRows);

        WatermarkResult<List<Map<String, Object>>> coreResult;
        if (strategies == null || strategies.isEmpty()) {
            coreResult = core.embed(rows, columns, payload);
        } else {
            coreResult = core.embed(rows, columns, payload, strategies);
        }

        return buildEmbedResult(chunk, coreResult);
    }

    /**
     * 列级能力与容量分析（列级决策链第一步）。
     *
     * <p>逐列返回支持的策略类型、非空单元格数、独立投票者数与容量估算；
     * 并给出跨列全局去重的联合投票者数与启发式 {@code suggestPlan()} 建议。
     * 不修改输入数据。</p>
     *
     * @param chunk   待分析的数据块
     * @param payload 水印载荷（仅取 UTF-8 字节数做容量口径）
     * @return 列级分析结果
     */
    public TableAnalysis analyze(TableData chunk, String payload) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(payload, "payload");

        List<String> columns = chunk.getColumnNames();
        List<Map<String, Object>> rows = new ArrayList<>(chunk.getRows());
        List<ColumnAnalysis> columnsAnalysis = core.analyzeColumns(rows, columns, payload);
        int globalVoters = core.countDistinctVoters(rows, columns);
        return new TableAnalysis(chunk.getTableName(), chunk.getRowCount(), payload,
                columnsAnalysis, globalVoters, core.getMinRepetition());
    }

    /**
     * 按列计划嵌入水印（列级决策链第三步）。
     *
     * <p>计划语义见 {@link ColumnPlan}：{@link ColumnPlan#auto()} 等同于
     * {@link #embed(TableData, String)}；显式计划只影响计划中的列，
     * 含任一 simple 类型的列走 simple 路径，全 bit 列走 bit 路径（槽位池全局共享，老数据兼容）。</p>
     *
     * <p><b>输入 {@code chunk} 不会被原地修改</b>；用返回结果的
     * {@link DatabaseEmbedResult#getModifiedTable()} 写回，
     * {@link DatabaseEmbedResult#getCellsModifiedByColumn()} 可缩小 UPDATE SET 列范围。</p>
     *
     * @param chunk   待嵌入的数据块
     * @param payload 水印载荷字符串
     * @param plan    列计划（{@code null} 等同于 {@link ColumnPlan#auto()}）
     * @return 本次嵌入的统计结果（含按列修改统计）
     */
    public DatabaseEmbedResult embed(TableData chunk, String payload, ColumnPlan plan) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(payload, "payload");
        if (plan == null) plan = ColumnPlan.auto();

        List<String> columns = chunk.getColumnNames();
        List<Map<String, Object>> originalRows = chunk.getRows();
        List<Map<String, Object>> rows = new ArrayList<>(originalRows);

        WatermarkResult<List<Map<String, Object>>> coreResult;
        if (plan.isAuto()) {
            coreResult = core.embed(rows, columns, payload);
        } else {
            coreResult = core.embed(rows, plan.asMap(), payload);
        }

        return buildEmbedResult(chunk, coreResult);
    }

    /**
     * 从单块 {@link TableData} 提取水印，按列计划过滤候选策略。
     *
     * <p>计划语义与 {@link #embed(TableData, String, ColumnPlan)} 对应：
     * 全 bit 列仅参与 bit 档提取、含 simple 类型列仅参与 simple 档提取；
     * {@link ColumnPlan#auto()} 等同于 {@link #extract(TableData)}（两档都尝试）。</p>
     *
     * <p>输入 {@code chunk} 不会被修改（提取是只读操作）。</p>
     *
     * @param chunk 待提取的数据块
     * @param plan  列计划
     * @return 本次提取的结果（含载荷、置信度、策略命中）
     */
    public DatabaseExtractResult extract(TableData chunk, ColumnPlan plan) {
        Objects.requireNonNull(chunk, "chunk");
        if (plan == null) plan = ColumnPlan.auto();

        List<String> columns = chunk.getColumnNames();
        // 防御性拷贝：core.extract 不应该改输入，但仍拷贝以隔离外部副作用
        List<Map<String, Object>> rows = new ArrayList<>(chunk.getRows());

        WatermarkResult<String> coreResult;
        if (plan.isAuto()) {
            coreResult = core.extract(rows, columns);
        } else {
            coreResult = core.extract(rows, plan.asMap());
        }
        return DatabaseExtractResult.fromCore(coreResult, chunk.getRowCount());
    }

    /**
     * 统一构造单块嵌入结果：优先使用 core 回填的按列修改统计（新旧嵌入路径均已设置），
     * core 未统计时回退到独立逐格对比。
     */
    private DatabaseEmbedResult buildEmbedResult(TableData chunk,
                                                 WatermarkResult<List<Map<String, Object>>> coreResult) {
        List<String> columns = chunk.getColumnNames();

        // 构造修改后的 TableData：core 返回的 rows 是新的 List（内部 Map 也是新的），与原 chunk 隔离
        TableData modified = null;
        if (coreResult.isSuccess() && coreResult.getData() != null) {
            modified = new TableData(chunk.getTableName(), columns, coreResult.getData());
        }

        // core 已在嵌入路径统一回填按列统计；理论兜底：core 未统计时独立对比
        Map<String, Integer> byColumn = coreResult.getModifiedCellsByColumn();
        int modifiedRows = coreResult.getModifiedRowCount();
        int cellsModified = 0;
        for (Integer v : byColumn.values()) cellsModified += v;
        if (byColumn.isEmpty() && modifiedRows < 0) {
            cellsModified = countModifiedCells(chunk.getRows(), coreResult.getData(), columns);
        }

        return DatabaseEmbedResult.fromCore(coreResult, chunk.getRowCount(),
                cellsModified, byColumn, modifiedRows, modified);
    }

    /**
     * 从单块 {@link TableData} 提取水印。
     *
     * <p>输入 {@code chunk} 不会被修改（提取是只读操作）。
     *
     * @param chunk 待提取的数据块
     * @return 本次提取的结果（含载荷、置信度、策略命中）
     */
    public DatabaseExtractResult extract(TableData chunk) {
        return extract(chunk, (List<WatermarkType>) null);
    }

    /**
     * 从单块 {@link TableData} 提取水印，可指定候选策略白名单。
     *
     * <p>输入 {@code chunk} 不会被修改（提取是只读操作）。
     *
     * <p>{@code types} 是<b>候选策略过滤</b>（null/空表示不限）：提取端按每个单元格上
     * 实际存在的水印痕迹自动选择策略，无需与嵌入端逐格一致；
     * 显式指定可缩小候选范围（例如确认只有 InvisiblePadding 嵌入时）。
     *
     * @param chunk 待提取的数据块
     * @param types 候选策略白名单；null/空表示全部
     * @return 本次提取的结果（含载荷、置信度、策略命中）
     */
    public DatabaseExtractResult extract(TableData chunk, List<WatermarkType> types) {
        Objects.requireNonNull(chunk, "chunk");

        List<String> columns = chunk.getColumnNames();
        // 防御性拷贝：core.extract 不应该改输入，但仍拷贝以隔离外部副作用
        List<Map<String, Object>> rows = new ArrayList<>(chunk.getRows());

        WatermarkResult<String> coreResult = core.extract(rows, columns, types);
        return DatabaseExtractResult.fromCore(coreResult, chunk.getRowCount());
    }

    /**
     * 判断单块 {@link TableData} 是否可被水印（哪些策略可用）。
     * 不修改输入数据。
     *
     * @param chunk   待分析的数据块
     * @param payload 载荷字符串（仅用于校验）
     * @return 可用策略集合
     */
    public Set<WatermarkType> canWatermark(TableData chunk, String payload) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(payload, "payload");
        List<Map<String, Object>> rows = new ArrayList<>(chunk.getRows());
        return core.canWatermark(rows, chunk.getColumnNames());
    }

    // ============================================================
    // 流式 API（WatermarkSession + 回调版 ChunkSource）
    // ============================================================

    /**
     * 新建流式嵌入会话，按整批自动决策（等价于 {@code ColumnPlan.auto()}）。
     *
     * <p>会话逐批嵌入、逐批返回可写回的数据，内存 O(批大小)；
     * 语义是「逐批独立嵌入」，与「全表一次性 embed」不等价（详见 {@link WatermarkSession}）。
     *
     * @param payload 水印载荷
     * @return 新建会话；一张表一个会话
     */
    public WatermarkSession newEmbedSession(String payload) {
        return newEmbedSession(payload, ColumnPlan.auto());
    }

    /**
     * 新建流式嵌入会话，使用指定列计划。
     *
     * @param payload 水印载荷
     * @param plan    列计划；{@code null} 等同于 {@link ColumnPlan#auto()}
     * @return 新建会话；一张表一个会话
     */
    public WatermarkSession newEmbedSession(String payload, ColumnPlan plan) {
        Objects.requireNonNull(payload, "payload");
        return new WatermarkSession(this, payload, plan);
    }

    /**
     * 对 {@link ChunkSource} 的全部数据块流式嵌入（自动列决策），每块成功后回调写回。
     *
     * <p>等价于：
     * <pre>{@code
     * WatermarkSession s = wm.newEmbedSession(payload);
     * while (source.hasNext()) {
     *     DatabaseEmbedResult r = s.feed(source.nextChunk());
     *     if (r.getModifiedTable() != null) callback.onChunkEmbedded(r.getModifiedTable(), r);
     * }
     * s.finish();
     * }</pre>
     *
     * @param source   数据源，按块顺序提供数据；方法返回前必定 {@code close()}
     * @param payload  水印载荷
     * @param callback 每块成功后回调（失败块不回调），非 {@code null}；
     *                 抛异常将中断循环并向调用方传播
     * @return 成功批的跨块聚合统计（{@code modifiedTable} 恒为 {@code null}，数据已逐块交出）
     * @throws Exception {@code ChunkSource} 或 {@code callback} 抛出的异常
     */
    public DatabaseEmbedResult embed(ChunkSource source, String payload,
                                     ChunkEmbedCallback callback) throws Exception {
        return embed(source, payload, null, callback);
    }

    /**
     * 对 {@link ChunkSource} 的全部数据块流式嵌入，使用指定列计划，每块成功后回调写回。
     *
     * <p>每块独立嵌入完整载荷与头部；失败块（无可用单元格 / 容量不足）不回调、
     * 不计入 {@code chunksProcessed}，但会计入返回结果的
     * {@link DatabaseEmbedResult#getFailedChunks()}——漏嵌必须能从返回值看出来。
     *
     * <p>{@link ChunkSource#close()} 在本方法返回前必定被调用：
     * 正常结束时 close 异常直接上抛（不静默）；中途已抛异常时，close 异常挂到其
     * {@code suppressed} 上，主异常照常抛出，不会被关闭失败顶替。
     *
     * @param source   数据源
     * @param payload  水印载荷
     * @param plan     列计划；{@code null} 等同于 {@link ColumnPlan#auto()}
     * @param callback 每块成功后的写回回调，非 {@code null}
     * @return 成功批的跨块聚合统计（含失败批数）
     * @throws Exception {@code ChunkSource}、{@code callback} 或 {@code close()} 抛出的异常
     */
    public DatabaseEmbedResult embed(ChunkSource source, String payload, ColumnPlan plan,
                                     ChunkEmbedCallback callback) throws Exception {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(callback, "callback");

        WatermarkSession session = newEmbedSession(payload, plan);
        try {
            while (source.hasNext()) {
                DatabaseEmbedResult batch = session.feed(source.nextChunk());
                TableData modified = batch.getModifiedTable();
                if (modified != null) {
                    callback.onChunkEmbedded(modified, batch);
                }
            }
        } catch (Exception primary) {
            closeSource(source, primary);
            throw primary;
        } catch (Error primary) {
            closeSource(source, primary);
            throw primary;
        }
        closeSource(source, null);
        return session.finish();
    }

    /**
     * 从 {@link ChunkSource} 提供的全部数据块顺序提取水印，跨块多数投票得出载荷。
     *
     * <p>输入数据不会被修改（提取是只读操作）。
     */
    public DatabaseExtractResult extract(ChunkSource source) throws Exception {
        return extract(source, null);
    }

    /**
     * 从 {@link ChunkSource} 提供的全部数据块顺序提取水印，跨块多数投票得出载荷，
     * 可指定候选策略白名单（逐块用 {@code types} 过滤候选策略）。
     *
     * <p>输入数据不会被修改（提取是只读操作）。
     *
     * <p>{@link ChunkSource#close()} 必定被调用：正常结束时 close 异常直接上抛；
     * 中途已抛异常时 close 异常挂 {@code suppressed}，不覆盖主异常。
     *
     * @param source 数据源，按块顺序提供数据
     * @param types  候选策略白名单；null/空表示全部
     * @return 跨块聚合后的提取结果
     * @throws Exception 透传 {@link ChunkSource#hasNext()} / {@link ChunkSource#nextChunk()}
     *         或 {@link ChunkSource#close()} 抛出的异常
     */
    public DatabaseExtractResult extract(ChunkSource source, List<WatermarkType> types) throws Exception {
        Objects.requireNonNull(source, "source");

        List<DatabaseExtractResult> partials = new ArrayList<>();
        try {
            while (source.hasNext()) {
                TableData chunk = source.nextChunk();
                partials.add(extract(chunk, types));
            }
        } catch (Exception primary) {
            closeSource(source, primary);
            throw primary;
        } catch (Error primary) {
            closeSource(source, primary);
            throw primary;
        }
        closeSource(source, null);
        return aggregateExtract(partials);
    }

    /**
     * 聚合多次单块嵌入的结果（{@link WatermarkSession#finish()} 内部即用它；
     * 调用方自己管理分批循环时也可直接调用）。
     * 直接委托给 {@link DatabaseEmbedResult#aggregate(List)}。
     */
    public static DatabaseEmbedResult aggregateEmbed(List<DatabaseEmbedResult> partials) {
        return DatabaseEmbedResult.aggregate(partials);
    }

    /**
     * 聚合多次单块提取的结果（多数投票 + 行数加权置信度）。
     * 直接委托给 {@link DatabaseExtractResult#aggregate(List)}。
     */
    public static DatabaseExtractResult aggregateExtract(List<DatabaseExtractResult> partials) {
        return DatabaseExtractResult.aggregate(partials);
    }

    // ============================================================
    // 内部辅助
    // ============================================================

    /**
     * 关闭数据源，并按「是否已有主异常」决定 close 异常的去向。
     *
     * <p>不能用「已读了几批」之类的状态去猜有没有主异常——那个判据两头都会错：
     * 正常读完再 close 失败会被静默吞掉（调用方以为成功，实则连接泄漏）；
     * 第一块就失败时 close 异常会把真正的异常顶替掉。这里改为显式传主异常：
     * <ul>
     *   <li>{@code primary != null}：close 异常挂 {@code suppressed}，主异常照常向外抛</li>
     *   <li>{@code primary == null}：close 异常直接上抛，不静默</li>
     * </ul>
     */
    private static void closeSource(ChunkSource source, Throwable primary) throws Exception {
        try {
            source.close();
        } catch (Exception closeEx) {
            if (primary != null) {
                primary.addSuppressed(closeEx);
            } else {
                throw closeEx;
            }
        }
    }

    /**
     * 统计被 core 修改的单元格数。
     * 对比输入 rows 与 core 返回的 watermarked rows（Map 深拷贝），
     * 数出哪些 (row, col) 的 value 发生了变化。
     *
     * <p>此方法独立于 core 层的 totalCells 字段——core 对 embed 路径不设置
     * totalCells（仅 extract 路径设置），Database 层自行统计更可靠。
     */
    private static int countModifiedCells(List<Map<String, Object>> original,
                                          List<Map<String, Object>> watermarked,
                                          List<String> columns) {
        if (watermarked == null) return 0;
        int count = 0;
        int maxRows = Math.min(original.size(), watermarked.size());
        for (int r = 0; r < maxRows; r++) {
            Map<String, Object> origRow = original.get(r);
            Map<String, Object> wmRow = watermarked.get(r);
            if (wmRow == null) continue;
            for (String col : columns) {
                if (!Objects.equals(origRow.get(col), wmRow.get(col))) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * 包内访问：暴露核心实例，供流式/提取 API 使用。
     */
    Watermarker getCore() {
        return core;
    }
}