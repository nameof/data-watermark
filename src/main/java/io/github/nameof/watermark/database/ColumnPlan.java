package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.WatermarkType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「列 → 策略白名单」计划：调用方按列决策后的执行输入。
 *
 * <p>两种形态：</p>
 * <ul>
 *   <li>{@link #auto()}：整批自动选择（与旧 API 传 null 策略的行为一致）；</li>
 *   <li>{@link #of(Map)}：显式列计划——只包含调用方决定参与嵌入/提取的列，
 *       每列给出候选 {@link WatermarkType} 白名单（可含多个，嵌入端按注册顺序取首个命中者）。</li>
 * </ul>
 *
 * <p>本类是不可变值对象，构造时完成全部校验（null 列名、空/含 null 的策略列表都会抛
 * {@link IllegalArgumentException}），把「调用方 bug 的空计划」与「有意的自动模式」显式区分开。</p>
 *
 * <p>典型用法：</p>
 * <pre>{@code
 * Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
 * plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
 * plan.put("score",  Collections.singletonList(WatermarkType.BIT_NUMERIC_LSB));
 * DatabaseEmbedResult r = wm.embed(chunk, "WM2026", ColumnPlan.of(plan));
 * }</pre>
 */
public final class ColumnPlan {

    private static final ColumnPlan AUTO = new ColumnPlan(null);

    /** null 表示 auto 形态；非 null 时为不可变 LinkedHashMap */
    private final Map<String, List<WatermarkType>> columnTypes;

    private ColumnPlan(Map<String, List<WatermarkType>> columnTypes) {
        this.columnTypes = columnTypes;
    }

    /**
     * 自动模式：不指定任何列与策略，行为与「embed(chunk, payload)」一致
     * （整批自动选择，bit 优先、容量不足降级 simple）。
     */
    public static ColumnPlan auto() {
        return AUTO;
    }

    /**
     * 显式列计划。
     *
     * @param columnTypes 列名 → 策略白名单（保持传入顺序）；不允许 null/空 map、
     *                    null/空列名、null/空策略列表、列表含 null 元素
     * @return 不可变的列计划
     * @throws IllegalArgumentException 参数不合法时
     */
    public static ColumnPlan of(Map<String, List<WatermarkType>> columnTypes) {
        if (columnTypes == null || columnTypes.isEmpty()) {
            throw new IllegalArgumentException("列计划不能为空；整批自动请使用 ColumnPlan.auto()");
        }
        LinkedHashMap<String, List<WatermarkType>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<WatermarkType>> e : columnTypes.entrySet()) {
            String col = e.getKey();
            List<WatermarkType> types = e.getValue();
            if (col == null || col.trim().isEmpty()) {
                throw new IllegalArgumentException("列计划包含空列名");
            }
            if (types == null || types.isEmpty()) {
                throw new IllegalArgumentException("列 '" + col + "' 的策略列表为空；"
                        + "不参与嵌入/提取的列请不要加入计划");
            }
            for (WatermarkType t : types) {
                if (t == null) {
                    throw new IllegalArgumentException("列 '" + col + "' 的策略列表包含 null 元素");
                }
            }
            copy.put(col, Collections.unmodifiableList(new ArrayList<>(types)));
        }
        return new ColumnPlan(Collections.unmodifiableMap(copy));
    }

    /**
     * 是否为自动模式。
     */
    public boolean isAuto() {
        return columnTypes == null;
    }

    /**
     * 指定列的策略白名单；未列入计划的列返回 null（表示该列不参与）。
     * {@link #auto()} 形态下恒返回 null。
     */
    public List<WatermarkType> typesFor(String column) {
        return columnTypes == null ? null : columnTypes.get(column);
    }

    /**
     * 计划中的列名集合（保持顺序）；auto 形态返回空集合。
     */
    public Set<String> columns() {
        return columnTypes == null ? Collections.<String>emptySet() : columnTypes.keySet();
    }

    /**
     * 以核心层 Map 形态暴露计划（LinkedHashMap，不可变）；auto 形态返回 null。
     * 供 {@code DatabaseWatermarker} 调用核心 API 使用。
     */
    Map<String, List<WatermarkType>> asMap() {
        return columnTypes;
    }

    @Override
    public String toString() {
        return isAuto() ? "ColumnPlan{auto}" : "ColumnPlan" + columnTypes;
    }
}
