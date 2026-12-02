package io.github.nameof.watermark.core;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 单列的水印能力分析结果（不可变值对象）。
 *
 * <p>由 {@link Watermarker#analyzeColumns(List, List, String)} 逐列产出，
 * 供调用方按「列 → 策略」决策（配合 {@code Watermarker.embed(table, Map, String)}）。
 *
 * <p><b>supportedTypes 是无过滤并集</b>：任一非空单元格命中即入选（见
 * {@link #getMatchedCellsByType()}），不做过滤或推荐——决策权在调用方。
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
    /** 每种类型命中的非 null 单元格数（见 {@link #getMatchedCellsByType()}） */
    private final Map<WatermarkType, Integer> matchedCellsByType;
    /** 非 null 单元格数 */
    private final int nonNullCells;
    /** 列内去重后的独立投票者数（stableKey 口径） */
    private final int distinctVoters;
    private final int minRepetition;

    ColumnAnalysis(String column, LinkedHashSet<WatermarkType> supportedTypes,
                   Map<WatermarkType, Integer> matchedCellsByType,
                   int nonNullCells, int distinctVoters, int minRepetition) {
        this.column = column;
        this.supportedTypes = Collections.unmodifiableSet(new LinkedHashSet<>(supportedTypes));
        this.matchedCellsByType = Collections.unmodifiableMap(new EnumMap<>(matchedCellsByType));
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
     * 每种 {@link #getSupportedTypes() 支持类型} 命中的非 null 单元格数
     * （不可变 Map，缺失的类型计 0）。
     *
     * <p><b>计数口径有重叠</b>：{@code canWatermark} 回答「能否嵌入」而非互斥路由——
     * 例如纯中文串会同时命中 {@code BIT_CHINESE_ZERO_WIDTH} 与两个 simple 类型。
     * 用途是<b>内容占比决策</b>：如 remark 列「备注1/2/3 + 一个孤例 abcd」时，
     * {@code BIT_LATIN_HOMOGLYPH} 命中 1 格而 {@code BIT_CHINESE_ZERO_WIDTH} 命中 4 格，
     * 调用方可据此判断 Latin 只是孤例、不足以单独支撑水印，从而只给该列规划 Chinese。
     * bit 类型之间的占比对比最有决策价值（simple 两个类型对任意非空字符串恒命中，
     * 占比恒等于 nonNullCells，参考意义有限）。
     */
    public Map<WatermarkType, Integer> getMatchedCellsByType() {
        return matchedCellsByType;
    }

    /**
     * 指定类型命中的非 null 单元格数（未命中为 0，不抛异常）。
     */
    public int getMatchedCells(WatermarkType type) {
        Integer n = matchedCellsByType.get(type);
        return n == null ? 0 : n;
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
                + ", matched=" + matchedCellsByType
                + ", nonNullCells=" + nonNullCells + ", distinctVoters=" + distinctVoters + "}";
    }
}
