package io.github.nameof.watermark.database;

import io.github.nameof.watermark.io.TableData;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 大表流式嵌入会话：调用方逐批喂入、立即拿回该批的修改后数据，内存占用 O(批大小)。
 *
 * <p>由 {@link DatabaseWatermarker#newEmbedSession(String)} /
 * {@link DatabaseWatermarker#newEmbedSession(String, ColumnPlan)} 创建，
 * 一个会话绑定一份 {@code payload} + 一份 {@link ColumnPlan}，对应<b>一张表的一次嵌入</b>。
 *
 * <h2>两种等价写法</h2>
 * <pre>{@code
 * // 写法 1：会话（适合读一批、改一批、写一批的管道）
 * try (ChunkSource src = new MyJdbcChunkSource(conn, "orders", 2000)) {
 *     WatermarkSession s = wm.newEmbedSession("WM-2026", plan);
 *     while (src.hasNext()) {
 *         DatabaseEmbedResult batch = s.feed(src.nextChunk());   // 本批即可写回
 *         TableData modified = batch.getModifiedTable();
 *         if (modified != null) writeBack(modified, batch.getCellsModifiedByColumn());
 *     }
 *     DatabaseEmbedResult total = s.finish();
 * }
 *
 * // 写法 2：回调版（等价，库帮你循环 + 关源）
 * DatabaseEmbedResult total = wm.embed(src, "WM-2026", plan, (modified, batch) ->
 *     writeBack(modified, batch.getCellsModifiedByColumn()));
 * }</pre>
 *
 * <h2>语义（务必与「全表一次性嵌入」区分）</h2>
 * <ul>
 *   <li>本会话 = <b>逐批独立嵌入</b>：每批都独立嵌入完整载荷 + 完整头部。它与
 *       「调用方自己 while 循环逐批 embed，再聚合统计」<b>统计口径等价</b>，
 *       但<b>不等于</b>把整表一次性交给 {@code embed(TableData, ...)}（后者跨批共享槽位池）。</li>
 *   <li>失败批（如该批无可用单元格 / 容量不足）：{@link #feed(TableData)} 正常返回
 *       failure 结果（{@code getModifiedTable()} 为 {@code null}），<b>不抛异常</b>、
 *       <b>不计入聚合统计</b>，只累加 {@link #getFailedBatches()}。</li>
 *   <li>因此聚合结果只描述「真正被写回的数据」：{@code getChunksProcessed()} 为成功批数。</li>
 * </ul>
 *
 * <h2>使用约束</h2>
 * <ul>
 *   <li>{@link #finish()} 之后再调 {@link #feed(TableData)} 抛 {@link IllegalStateException}
 *       （聚合已冻结，继续喂数据会静默丢失统计）。</li>
 *   <li><b>非线程安全</b>：一个会话只在一个线程里顺序使用，一张表一个会话。</li>
 *   <li>会话<b>持有</b>每批的统计对象（不持有 TableData 副本），因此大数据量下内存仍与批数成正比，
 *       但每批常数极小；若批数极多且只关心总计，仍建议用回调版。</li>
 * </ul>
 *
 * @author chengpan
 */
public final class WatermarkSession {

    private final DatabaseWatermarker owner;
    private final String payload;
    private final ColumnPlan plan;

    /** 仅成功批的统计，用于 finish 聚合；失败批不入列表 */
    private final List<DatabaseEmbedResult> partials = new ArrayList<>();

    private int batchesFed;
    private int failedBatches;

    /** 聚合结果缓存；非 null 即表示会话已结束 */
    private DatabaseEmbedResult aggregated;

    /**
     * 包内可见：仅由 {@link DatabaseWatermarker#newEmbedSession} 创建。
     * {@code plan} 为 {@code null} 时归一化为 {@link ColumnPlan#auto()}。
     */
    WatermarkSession(DatabaseWatermarker owner, String payload, ColumnPlan plan) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.payload = Objects.requireNonNull(payload, "payload");
        this.plan = plan == null ? ColumnPlan.auto() : plan;
    }

    /**
     * 嵌入一批数据，立即返回该批结果。
     *
     * <p>成功时返回结果的 {@link DatabaseEmbedResult#getModifiedTable()} 非 {@code null}，
     * 调用方应<b>立刻</b>用它写回；失败时返回 failure 结果（{@code modifiedTable} 为
     * {@code null}），该批不计入最终聚合。
     *
     * <p>输入 {@code batch} 不会被原地修改（深拷贝语义），写回必须使用返回值。
     *
     * @param batch 待嵌入的数据块，非 {@code null}
     * @return 该批的嵌入结果
     * @throws IllegalStateException {@link #finish()} 已被调用
     */
    public DatabaseEmbedResult feed(TableData batch) {
        if (aggregated != null) {
            throw new IllegalStateException(
                "会话已结束（finish() 已调用），不能再 feed；请新建会话");
        }
        Objects.requireNonNull(batch, "batch");

        DatabaseEmbedResult result = owner.embed(batch, payload, plan);
        batchesFed++;
        // 单批失败的唯一表征：buildEmbedResult 在 core 未成功时把 modifiedTable 置 null
        if (result.getModifiedTable() == null) {
            failedBatches++;
        } else {
            partials.add(result);
        }
        return result;
    }

    /**
     * 结束会话并返回跨批聚合统计。幂等：二次调用返回同一份缓存结果。
     *
     * <p>聚合口径为「全部成功批求和」；{@code getModifiedTable()} 恒为 {@code null}
     * （多批无法合并为一张表）——写回已在 {@link #feed(TableData)} 阶段完成。
     *
     * <p>失败批不在 partials 里，但它们的数量会并入结果的
     * {@link DatabaseEmbedResult#getFailedChunks()}，与 {@link #getFailedBatches()} 一致。
     * 因此调用方不必持有会话，也能从聚合结果判断有没有漏嵌。
     *
     * @return 跨批聚合结果；没有任何成功批时返回全零计数 + 失败批数的结果
     */
    public DatabaseEmbedResult finish() {
        if (aggregated == null) {
            // 失败批不进 partials，必须显式把计数带进聚合，否则「漏嵌」在结果里彻底消失
            aggregated = DatabaseEmbedResult.aggregate(partials, failedBatches);
        }
        return aggregated;
    }

    /**
     * 累计喂入的批数（含失败批）。
     */
    public int getBatchesFed() {
        return batchesFed;
    }

    /**
     * 失败批数：这些批没有任何单元格被修改，调用方通常需要单独告警或重试。
     */
    public int getFailedBatches() {
        return failedBatches;
    }

    /**
     * 会话是否已结束（{@link #finish()} 已调用）。
     */
    public boolean isFinished() {
        return aggregated != null;
    }

    /**
     * 会话绑定的载荷（便于调用方日志/审计）。
     */
    public String getPayload() {
        return payload;
    }

    /**
     * 会话绑定的列计划（{@link ColumnPlan#auto()} 或显式计划）。
     */
    public ColumnPlan getPlan() {
        return plan;
    }

    @Override
    public String toString() {
        return "WatermarkSession{payload='" + payload + "', plan=" + plan
            + ", batchesFed=" + batchesFed + ", failed=" + failedBatches
            + ", finished=" + isFinished() + '}';
    }
}
