package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.WatermarkResult;
import io.github.nameof.watermark.core.WatermarkType;
import io.github.nameof.watermark.io.TableData;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 一次嵌入（{@code DatabaseWatermarker.embed(...)}）的聚合结果。
 *
 * <p>包含跨块的统计信息：
 * <ul>
 *   <li>处理了多少块（{@link #getChunksProcessed()}）</li>
 *   <li>累计修改了多少行（{@link #getRowsModified()}）</li>
 *   <li>累计修改了多少单元（{@link #getCellsModified()}）</li>
 *   <li>水印涉及的列名（{@link #getInvolvedColumns()}，跨块取并集去重）</li>
 *   <li>每种 {@link WatermarkType} 的单元使用数（{@link #getStrategyUsage()}）</li>
 *   <li>失败的批数（{@link #getFailedChunks()}）</li>
 * </ul>
 *
 * <p><b>失败批是显式可查的</b>：{@code getFailedChunks() > 0} 表示本次多块嵌入中
 * 有若干批一个单元格都没能改（无可用单元格 / 容量不足 / 载荷超长），调用方据此
 * 告警或重试。这些批不计入 {@code chunksProcessed} / {@code rowsModified}，
 * 所以只看旧字段会以为「处理得很完整」。
 *
 * <p>本对象不持有跨块合并的 {@code TableData}——core 嵌入为<b>深拷贝语义</b>：
 * 输入 {@code TableData} 不会被修改，单块嵌入的修改后数据通过
 * {@link #getModifiedTable()} 获取（多块聚合时为 {@code null}，需逐块写回）。
 *
 * @author chengpan
 */
public final class DatabaseEmbedResult {

    private final int chunksProcessed;
    private final int rowsModified;
    private final int cellsModified;
    private final List<String> involvedColumns;
    private final EnumMap<WatermarkType, Integer> strategyUsage;
    /** 水印修改后的 {@link TableData}；多块聚合时为 {@code null}（无法表示合并表）*/
    private final TableData modifiedTable;
    /** 每列实际被修改的单元格数（跨块按列求和；不可变） */
    private final Map<String, Integer> cellsModifiedByColumn;
    /** 实际被修改的行数（≥1 列被改的行，跨块求和；失败块为 0） */
    private final int modifiedRowCount;
    /** 一个单元格都没能改的批数（含未进入 partials 的失败批） */
    private final int failedChunks;

    DatabaseEmbedResult(int chunksProcessed,
                        int rowsModified,
                        int cellsModified,
                        List<String> involvedColumns,
                        EnumMap<WatermarkType, Integer> strategyUsage,
                        TableData modifiedTable) {
        this(chunksProcessed, rowsModified, cellsModified, involvedColumns, strategyUsage,
                Collections.<String, Integer>emptyMap(), 0, modifiedTable, 0);
    }

    DatabaseEmbedResult(int chunksProcessed,
                        int rowsModified,
                        int cellsModified,
                        List<String> involvedColumns,
                        EnumMap<WatermarkType, Integer> strategyUsage,
                        Map<String, Integer> cellsModifiedByColumn,
                        int modifiedRowCount,
                        TableData modifiedTable) {
        this(chunksProcessed, rowsModified, cellsModified, involvedColumns, strategyUsage,
                cellsModifiedByColumn, modifiedRowCount, modifiedTable, 0);
    }

    DatabaseEmbedResult(int chunksProcessed,
                        int rowsModified,
                        int cellsModified,
                        List<String> involvedColumns,
                        EnumMap<WatermarkType, Integer> strategyUsage,
                        Map<String, Integer> cellsModifiedByColumn,
                        int modifiedRowCount,
                        TableData modifiedTable,
                        int failedChunks) {
        this.chunksProcessed = chunksProcessed;
        this.rowsModified = rowsModified;
        this.cellsModified = cellsModified;
        this.involvedColumns = Collections.unmodifiableList(new ArrayList<>(involvedColumns));
        this.strategyUsage = copyStrategyMap(strategyUsage);
        this.cellsModifiedByColumn = cellsModifiedByColumn == null
                ? Collections.<String, Integer>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(cellsModifiedByColumn));
        this.modifiedRowCount = Math.max(0, modifiedRowCount);
        this.modifiedTable = modifiedTable;
        this.failedChunks = Math.max(0, failedChunks);
    }

    /**
     * 处理了多少块数据。
     */
    public int getChunksProcessed() {
        return chunksProcessed;
    }

    /**
     * 累计修改的行数（所有块之和）。
     */
    public int getRowsModified() {
        return rowsModified;
    }

    /**
     * 累计修改的单元数（来自 core 层 {@link WatermarkResult#getTotalCells()} 求和）。
     */
    public int getCellsModified() {
        return cellsModified;
    }

    /**
     * 水印涉及的列名（跨块并集去重），不可变列表。
     */
    public List<String> getInvolvedColumns() {
        return involvedColumns;
    }

    /**
     * 每种 {@link WatermarkType} 修改的单元数。
     * 若本次嵌入调用方未指定策略（自动选择），本字段通常只有一个 key。
     */
    public EnumMap<WatermarkType, Integer> getStrategyUsage() {
        return copyStrategyMap(strategyUsage);
    }

    /**
     * 水印修改后的 {@link TableData}（仅单块嵌入时有值）。
     *
     * <p>调用方拿到此对象后可将其写回持久层（UPDATE 语句 / 文件重写 / 任意）。
     *
     * <p>由 {@link DatabaseWatermarker#embed(TableData, String, List)} 或
     * {@link DatabaseWatermarker#embed(TableData, String)} 返回时非空。
     * 由 {@link #aggregate(List)} 聚合得到时为 {@code null}（无法表示合并的多块表）。
     *
     * <p><b>非 {@code null} 也是「本批嵌入成功」的唯一判据</b>：单块嵌入失败（无可用单元格 /
     * 容量不足 / 载荷超长）时本字段为 {@code null}，且不抛异常。
     * {@link WatermarkSession#feed} 正是据此区分成功批与失败批。
     *
     * @return 修改后的 TableData，或 {@code null}
     */
    public TableData getModifiedTable() {
        return modifiedTable;
    }

    /**
     * 每列实际被修改的单元格数（不可变视图，跨块按列求和）。
     * <p>用于把写回范围缩小到实际被修改的列（例如 UPDATE 只 SET 这些列）。</p>
     */
    public Map<String, Integer> getCellsModifiedByColumn() {
        return cellsModifiedByColumn;
    }

    /**
     * 实际被修改的行数（≥1 列被改的行，跨块求和）。
     * <p>区别于 {@link #getRowsModified()}（处理过的行数，含未修改行）。</p>
     */
    public int getModifiedRowCount() {
        return modifiedRowCount;
    }

    /**
     * 失败的批数：这些批一个单元格都没能改（无可用单元格 / 容量不足 / 载荷超长）。
     *
     * <p>聚合结果里这个值**不会因为失败批没进 partials 而丢失**：
     * {@link WatermarkSession#finish()} 会把会话累计的失败批数一并合入，
     * 所以一次式 {@code embed(ChunkSource, ...)} 的返回值也能看出漏嵌。
     *
     * <p>单块结果里，取值只可能是 0（成功）或 1（该块失败）。
     *
     * @return 失败批数，≥0
     */
    public int getFailedChunks() {
        return failedChunks;
    }

    /**
     * 是否有批失败（等价于 {@code getFailedChunks() > 0}）。
     */
    public boolean hasFailures() {
        return failedChunks > 0;
    }

    /**
     * 聚合多次单块嵌入的结果。
     *
     * <p>聚合规则：
     * <ul>
     *   <li>{@code chunksProcessed}：求和</li>
     *   <li>{@code rowsModified}：求和</li>
     *   <li>{@code cellsModified}：求和</li>
     *   <li>{@code involvedColumns}：并集去重，保留首次出现顺序</li>
     *   <li>{@code strategyUsage}：每种 {@link WatermarkType} 的 value 求和</li>
     *   <li>{@code failedChunks}：各 partial 的失败批数求和</li>
     *   <li>{@code modifiedTable}：聚合后置 {@code null}（无法表示合并的多块表）</li>
     * </ul>
     *
     * <p>若调用方需要逐块写回，应在循环中逐个处理每个 partial 的
     * {@link #getModifiedTable()}，而不是用 aggregate 结果。
     *
     * @param partials 单块嵌入结果列表，可为空
     * @return 聚合后的结果；若 partials 为空，返回全零结果
     */
    public static DatabaseEmbedResult aggregate(List<DatabaseEmbedResult> partials) {
        return aggregate(partials, 0);
    }

    /**
     * 聚合单块结果，并额外计入「根本没进 partials 的失败批」。
     *
     * <p>流式会话只为成功批保留 partial（失败批不进列表），因此它必须把
     * {@code skippedFailedChunks} 传进来，否则聚合结果里的失败数会归零、
     * 调用方看到的又是一份「全部成功」的统计。
     *
     * @param partials            单块结果列表
     * @param skippedFailedChunks 未进入列表的失败批数，负值按 0 计
     */
    static DatabaseEmbedResult aggregate(List<DatabaseEmbedResult> partials,
                                         int skippedFailedChunks) {
        Objects.requireNonNull(partials, "partials");
        int failed = Math.max(0, skippedFailedChunks);
        if (partials.isEmpty()) {
            return new DatabaseEmbedResult(0, 0, 0,
                Collections.<String>emptyList(), new EnumMap<>(WatermarkType.class),
                Collections.<String, Integer>emptyMap(), 0, null, failed);
        }

        int chunks = 0;
        int rows = 0;
        int cells = 0;
        Set<String> cols = new LinkedHashSet<>();
        EnumMap<WatermarkType, Integer> usage = new EnumMap<>(WatermarkType.class);
        Map<String, Integer> byColumn = new LinkedHashMap<>();
        int modifiedRows = 0;

        for (DatabaseEmbedResult p : partials) {
            Objects.requireNonNull(p, "partial contains null");
            chunks += p.chunksProcessed;
            rows += p.rowsModified;
            cells += p.cellsModified;
            cols.addAll(p.involvedColumns);
            mergeStrategyMap(usage, p.strategyUsage);
            for (Map.Entry<String, Integer> e : p.cellsModifiedByColumn.entrySet()) {
                byColumn.merge(e.getKey(), e.getValue(), Integer::sum);
            }
            modifiedRows += p.modifiedRowCount;
            failed += p.failedChunks;
        }

        return new DatabaseEmbedResult(chunks, rows, cells, new ArrayList<>(cols), usage,
                byColumn, modifiedRows, null, failed);
    }

    /**
     * 从 core 层 {@link WatermarkResult} 构造单块结果。
     * 仅包内可见，供 {@link DatabaseWatermarker} 调用。
     *
     * <p><b>cellsModified 参数</b>由调用方独立统计（core 的 embed 路径不设置 totalCells，
     * 仅 extract 设置），传入 0 表示未统计。
     *
     * <p><b>归一化</b>：core 层 {@code totalCells} 字段未计算时为 -1（哨兵值），
     * 这里统一归一化为 0，避免污染跨块累加结果。
     *
     * @param modifiedTable 水印后的 TableData（用于写回），{@code null} 表示失败
     */
    static DatabaseEmbedResult fromCore(WatermarkResult<List<Map<String, Object>>> core,
                                        int rowsInChunk,
                                        int cellsModified,
                                        TableData modifiedTable) {
        return fromCore(core, rowsInChunk, cellsModified,
                Collections.<String, Integer>emptyMap(), 0, modifiedTable);
    }

    /**
     * 从 core 层 {@link WatermarkResult} 构造单块结果（含按列修改统计）。
     * 仅包内可见，供 {@link DatabaseWatermarker} 调用。
     *
     * @param cellsModifiedByColumn core 层统计的每列修改数；空表示未统计
     * @param modifiedRowCount      core 层统计的实际修改行数；&lt;0 表示未统计（归一化为 0）
     * @param modifiedTable         水印后的 TableData（用于写回），{@code null} 表示失败
     */
    static DatabaseEmbedResult fromCore(WatermarkResult<List<Map<String, Object>>> core,
                                        int rowsInChunk,
                                        int cellsModified,
                                        Map<String, Integer> cellsModifiedByColumn,
                                        int modifiedRowCount,
                                        TableData modifiedTable) {
        EnumMap<WatermarkType, Integer> usage = new EnumMap<>(WatermarkType.class);
        WatermarkType type = core.getWatermarkType();
        int coreCells = core.getTotalCells();
        if (coreCells < 0) coreCells = 0;  // 归一化 -1 → 0
        // 优先使用调用方统计的 cellsModified，回退到 core 的 totalCells
        int effectiveCells = cellsModified > 0 ? cellsModified : coreCells;
        if (type != null && core.isSuccess()) {
            usage.put(type, effectiveCells);
        }
        List<String> cols = core.getWatermarkedColumns();
        // 若调用方未传按列统计，回退用 core 的按列统计
        Map<String, Integer> effectiveByColumn =
                (cellsModifiedByColumn == null || cellsModifiedByColumn.isEmpty())
                        ? core.getModifiedCellsByColumn() : cellsModifiedByColumn;
        int effectiveRows = modifiedRowCount >= 0 ? modifiedRowCount : core.getModifiedRowCount();
        // 失败判据与 getModifiedTable() 口径一致：没有可写回的修改后数据 = 该批没嵌进去
        int failed = modifiedTable == null ? 1 : 0;
        return new DatabaseEmbedResult(
            1,
            rowsInChunk,
            effectiveCells,
            cols != null ? cols : Collections.<String>emptyList(),
            usage,
            effectiveByColumn,
            effectiveRows,
            modifiedTable,
            failed
        );
    }

    private static EnumMap<WatermarkType, Integer> copyStrategyMap(EnumMap<WatermarkType, Integer> src) {
        EnumMap<WatermarkType, Integer> copy = new EnumMap<>(WatermarkType.class);
        copy.putAll(src);
        return copy;
    }

    private static void mergeStrategyMap(EnumMap<WatermarkType, Integer> target,
                                         EnumMap<WatermarkType, Integer> source) {
        for (Map.Entry<WatermarkType, Integer> e : source.entrySet()) {
            target.merge(e.getKey(), e.getValue(), Integer::sum);
        }
    }

    @Override
    public String toString() {
        return "DatabaseEmbedResult{" +
            "chunks=" + chunksProcessed +
            ", rows=" + rowsModified +
            ", cells=" + cellsModified +
            ", cols=" + involvedColumns +
            ", strategies=" + strategyUsage +
            ", cellsByColumn=" + cellsModifiedByColumn +
            ", modifiedRows=" + modifiedRowCount +
            ", failedChunks=" + failedChunks +
            '}';
    }
}