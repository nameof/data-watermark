package io.github.nameof.watermark.database;

import io.github.nameof.watermark.io.TableData;

/**
 * 分块嵌入的逐块回调：每块嵌入成功后立即拿到「这一块的修改后数据」，
 * 供调用方当场写回（UPDATE / 文件重写 / 消息投递 / 任意），无需把整表攒在内存里。
 *
 * <p><b>调用时机</b>：{@link DatabaseWatermarker#embed(ChunkSource, String, ChunkEmbedCallback)}
 * 在每块嵌入成功后同步调用一次，{@code modifiedChunk} 恒非 {@code null}；
 * <b>失败块不回调</b>（例如该块没有可嵌入的单元格、容量不足），失败信息由
 * {@code batchResult} 的统计字段表达，调用方可在返回值中观察。
 *
 * <p><b>异常语义</b>：本方法抛出的任何异常都会原样向
 * {@code embed(...)} 的调用方传播，并中断后续分块的读取（已回调的块视为已写回，
 * 调用方需自行保证写回的幂等或事务性）。
 *
 * <p><b>线程</b>：与 {@code ChunkSource} 一致，单线程顺序调用，无需自行加锁。
 *
 * <p>典型用法（JDBC 逐块写回）：
 * <pre>{@code
 * DatabaseEmbedResult total = wm.embed(source, "WM-2026", plan, (modified, batch) -> {
 *     updater.updateById(modified.getRows(), batch.getInvolvedColumns());
 * });
 * }</pre>
 *
 * @author chengpan
 */
@FunctionalInterface
public interface ChunkEmbedCallback {

    /**
     * 单块嵌入成功后的回调。
     *
     * @param modifiedChunk 该块的修改后数据，非 {@code null}；可直接用于写回
     * @param batchResult   该块的统计结果（含按列修改数、修改行数、策略用量）
     * @throws Exception 抛出后中断整个分块循环并向调用方传播
     */
    void onChunkEmbedded(TableData modifiedChunk, DatabaseEmbedResult batchResult) throws Exception;
}
