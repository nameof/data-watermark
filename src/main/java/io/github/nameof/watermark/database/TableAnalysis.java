package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.ColumnAnalysis;
import io.github.nameof.watermark.core.WatermarkType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单块数据的列级水印能力分析结果（不可变值对象）。
 *
 * <p>由 {@link DatabaseWatermarker#analyze(TableData, String)} 产出，是「列级决策链」
 * 的第一步：调用方根据每列支持的策略与容量统计，自行决策
 * {@link ColumnPlan}，再执行嵌入/提取。</p>
 *
 * <p><b>容量口径</b>：{@link ColumnAnalysis#getDistinctVoters()} 是<b>列内</b>去重的
 * 独立投票者数；bit-level 多列联合嵌入时槽位池<b>跨列全局去重</b>（相同值只算 1 票），
 * 联合容量请用 {@link #getGlobalDistinctVoters()}。</p>
 */
public final class TableAnalysis {

    private final String tableName;
    private final int rowCount;
    private final String payload;
    private final int payloadBytes;
    private final int minRepetition;
    /** 逐列分析结果（保持列序） */
    private final List<ColumnAnalysis> columns;
    /** 全部分析列跨列全局去重后的独立投票者数 */
    private final int globalDistinctVoters;

    TableAnalysis(String tableName, int rowCount, String payload,
                  List<ColumnAnalysis> columns, int globalDistinctVoters, int minRepetition) {
        this.tableName = tableName;
        this.rowCount = rowCount;
        this.payload = payload;
        this.payloadBytes = payload == null ? 0 : payload.getBytes(StandardCharsets.UTF_8).length;
        this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
        this.globalDistinctVoters = globalDistinctVoters;
        this.minRepetition = minRepetition;
    }

    public String getTableName() {
        return tableName;
    }

    public int getRowCount() {
        return rowCount;
    }

    /**
     * 分析时传入的水印载荷。
     */
    public String getPayload() {
        return payload;
    }

    /**
     * 载荷的 UTF-8 字节数（容量口径使用）。
     */
    public int getPayloadBytes() {
        return payloadBytes;
    }

    /**
     * 逐列分析结果（不可变，保持列序）。
     */
    public List<ColumnAnalysis> getColumns() {
        return columns;
    }

    /**
     * 按列名取单列分析结果；无则返回 {@code null}。
     */
    public ColumnAnalysis column(String name) {
        for (ColumnAnalysis ca : columns) {
            if (ca.getColumn().equals(name)) return ca;
        }
        return null;
    }

    /**
     * 全部分析列<b>跨列全局去重</b>后的独立投票者数（bit-level 多列联合嵌入的真实容量口径）。
     */
    public int getGlobalDistinctVoters() {
        return globalDistinctVoters;
    }

    /**
     * 便利建议：为每列给出推荐策略（调用方可自行采纳或覆盖）。
     * <ul>
     *   <li>列支持 bit 类型且以当前载荷字节数估算的重复因子 ≥ minRepetition
     *       → 推荐该列支持的全部 bit 类型（隐蔽性与鲁棒性最优）；</li>
     *   <li>否则 → 推荐该列支持的 simple 类型（容量需求低）；</li>
     *   <li>两者皆无 → 空列表（建议该列不参与水印）。</li>
     * </ul>
     * 返回的 map 保持列序；结果仅为启发式建议，调用方应结合业务约束
     * （字段长度、可改性、可见性要求）自行决策。
     */
    public Map<String, List<WatermarkType>> suggestPlan() {
        LinkedHashMap<String, List<WatermarkType>> plan = new LinkedHashMap<>();
        for (ColumnAnalysis ca : columns) {
            List<WatermarkType> suggestion = new ArrayList<>();
            boolean hasBit = false;
            List<WatermarkType> simpleTypes = new ArrayList<>();
            for (WatermarkType t : ca.getSupportedTypes()) {
                if (t.isBitLevel()) hasBit = true;
                else simpleTypes.add(t);
            }
            if (hasBit && ca.getRepetitionFor(payloadBytes) >= minRepetition) {
                for (WatermarkType t : ca.getSupportedTypes()) {
                    if (t.isBitLevel()) suggestion.add(t);
                }
            } else {
                suggestion.addAll(simpleTypes);
            }
            plan.put(ca.getColumn(), suggestion);
        }
        return plan;
    }

    @Override
    public String toString() {
        return "TableAnalysis{table='" + tableName + "', rows=" + rowCount
                + ", payloadBytes=" + payloadBytes + ", globalVoters=" + globalDistinctVoters
                + ", columns=" + columns + "}";
    }
}
