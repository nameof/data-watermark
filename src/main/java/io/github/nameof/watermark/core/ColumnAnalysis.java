package io.github.nameof.watermark.core;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 单列的水印能力分析结果（不可变值对象）。
 *
 * <p>由 {@link Watermarker#analyzeColumns(List, List, String)} 逐列产出，
 * 供调用方按「列 → 策略」决策（配合 {@code Watermarker.embed(table, Map, String)}）。
 *
 * <p><b>容量口径</b>：bit-level 的重复因子按<b>独立投票者数</b>（内容互不相同的单元格，
 * 经稳定键去重）计算。注意 {@link #getDistinctVoters()} 是<b>列内</b>去重；
 * 多列实际嵌入时槽位池是全局的（跨列相同值只算 1 票），
 * 跨列预估请用 {@code DatabaseWatermarker.analyze(...)} 返回的
 * {@code TableAnalysis.getGlobalDistinctVoters()}。
 */
public final class ColumnAnalysis {

    private final String column;
    /** 该列支持的水印类型（按策略注册顺序，bit 在前 simple 在后） */
    private final Set<WatermarkType> supportedTypes;
    /** 非 null 单元格数 */
    private final int nonNullCells;
    /** 列内去重后的独立投票者数（stableKey 口径） */
    private final int distinctVoters;
    private final int minRepetition;

    ColumnAnalysis(String column, LinkedHashSet<WatermarkType> supportedTypes,
                   int nonNullCells, int distinctVoters, int minRepetition) {
        this.column = column;
        this.supportedTypes = Collections.unmodifiableSet(new LinkedHashSet<>(supportedTypes));
        this.nonNullCells = nonNullCells;
        this.distinctVoters = distinctVoters;
        this.minRepetition = minRepetition;
    }

    public String getColumn() {
        return column;
    }

    /**
     * 该列支持的水印类型（不可变集合，按策略注册顺序）。
     */
    public Set<WatermarkType> getSupportedTypes() {
        return supportedTypes;
    }

    /**
     * 非 null 单元格数。
     */
    public int getNonNullCells() {
        return nonNullCells;
    }

    /**
     * 列内去重后的独立投票者数（stableKey 口径，数值列经末位量化）。
     */
    public int getDistinctVoters() {
        return distinctVoters;
    }

    /**
     * 以给定载荷字节数估算 bit-level 重复因子：
     * {@code R = 独立投票者数 / (头部槽 8 + (载荷字节+5)*8)}。
     *
     * @param payloadBytes 载荷 UTF-8 字节数
     * @return 估算重复因子（整数除法，向下取整）
     */
    public int getRepetitionFor(int payloadBytes) {
        int slotTotal = Watermarker.HEADER_CELLS + (payloadBytes + 5) * 8;
        return distinctVoters / slotTotal;
    }

    /**
     * 在满足最低重复因子（{@code WatermarkConfig.minRepetition}）的前提下，
     * 本列 bit-level 可承载的最大载荷字节数；不足以承载任何载荷时为 0。
     */
    public int getMaxBitPayloadBytes() {
        int rep = Math.max(1, minRepetition);
        int slotBudget = distinctVoters / rep - Watermarker.HEADER_CELLS;
        return Math.max(0, slotBudget / 8 - 5);
    }

    @Override
    public String toString() {
        return "ColumnAnalysis{column='" + column + "', types=" + supportedTypes
                + ", nonNullCells=" + nonNullCells + ", distinctVoters=" + distinctVoters + "}";
    }
}
