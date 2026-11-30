package io.github.nameof.watermark.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 列级能力分析回归：{@code analyzeColumns} / {@code countDistinctVoters} /
 * {@link ColumnAnalysis} 容量公式与嵌入端判定口径的一致性。
 */
public class WatermarkerColumnAnalysisTest {

    private static final String PAYLOAD = "WM-2026"; // 7 字节 → 编码 12 字节 → 96 bit → 槽总数 104
    private static final String SECRET = "analysis-secret";

    private static List<Map<String, Object>> table(int rows, boolean sparseTag) {
        List<Map<String, Object>> table = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "用户" + i);
            row.put("score", 10000 + i);
            row.put("dup", "same-value"); // 全列同值 → 独立投票者 = 1
            if (sparseTag) row.put("tag", i < 100 ? "标签" + i : null);
            table.add(row);
        }
        return table;
    }

    // ==================== 1. 每列 supportedTypes 与逐值判定一致 ====================

    @Test
    public void analyzeColumns_reportsPerColumnTypes() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<ColumnAnalysis> analyses = wm.analyzeColumns(table(50, false),
                Arrays.asList("name", "score", "dup"), PAYLOAD);

        assertEquals(3, analyses.size());

        ColumnAnalysis name = analyses.get(0);
        assertEquals("name", name.getColumn());
        assertTrue(name.getSupportedTypes().contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        assertTrue(name.getSupportedTypes().contains(WatermarkType.SIMPLE_SUFFIX_MARKER));
        assertFalse("中文列不含 Latin", name.getSupportedTypes().contains(WatermarkType.BIT_LATIN_HOMOGLYPH));
        assertFalse("中文列不含 Numeric", name.getSupportedTypes().contains(WatermarkType.BIT_NUMERIC_LSB));
        assertEquals(50, name.getNonNullCells());
        assertEquals(50, name.getDistinctVoters());

        ColumnAnalysis score = analyses.get(1);
        assertTrue(score.getSupportedTypes().contains(WatermarkType.BIT_NUMERIC_LSB));
        assertFalse("数值列不含 Chinese", score.getSupportedTypes().contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));

        ColumnAnalysis dup = analyses.get(2);
        assertEquals("全列同值：非空 600 中 50 个 cell，独立投票者仅 1", 1, dup.getDistinctVoters());
        assertEquals(50, dup.getNonNullCells());
    }

    // ==================== 2. 容量公式与嵌入端判定一致（临界数据对照） ====================

    @Test
    public void repetitionFor_matchesEmbedCapacityDecision() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));

        // 600 行 name 列：600 独立投票者 / 104 槽 = 5 ≥ minRepetition(5) → 分析预测可嵌 → 实际嵌入应成功
        List<ColumnAnalysis> ok = wm.analyzeColumns(table(600, false),
                Collections.singletonList("name"), PAYLOAD);
        assertEquals(5, ok.get(0).getRepetitionFor(7));
        Watermarker w1 = new Watermarker(new WatermarkConfig(SECRET));
        assertTrue("分析预测可嵌（R=5）→ 实际嵌入应成功",
                w1.embed(table(600, false),
                        Collections.singletonMap("name",
                                Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH)),
                        PAYLOAD).isSuccess());

        // 100 行：R = 100/104 = 0 < 5 → 分析预测不可嵌 → 实际嵌入应失败（容量消息）
        List<ColumnAnalysis> tight = wm.analyzeColumns(table(100, false),
                Collections.singletonList("name"), PAYLOAD);
        assertEquals(0, tight.get(0).getRepetitionFor(7));
        Watermarker w2 = new Watermarker(new WatermarkConfig(SECRET));
        WatermarkResult<List<Map<String, Object>>> failed = w2.embed(table(100, false),
                Collections.singletonMap("name",
                        Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH)),
                PAYLOAD);
        assertFalse("分析预测不可嵌（R=0）→ 实际嵌入应失败", failed.isSuccess());
        assertTrue(failed.getMessage().contains("可嵌入单元格不足"));

        // maxBitPayloadBytes：100 投票者 / 5 = 20 槽预算 → (20-8)/8-5 = -4 → 归 0
        assertEquals(0, tight.get(0).getMaxBitPayloadBytes());
        // 600 投票者 / 5 = 120 槽预算 → (120-8)/8-5 = 9 字节
        assertEquals(9, ok.get(0).getMaxBitPayloadBytes());
    }

    // ==================== 3. countDistinctVoters：跨列全局去重 ====================

    @Test
    public void countDistinctVoters_deduplicatesAcrossColumns() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<Map<String, Object>> t = table(100, false);

        // name 100（字符串键）+ score 100 行但数值稳定键做末位量化（10000..10099 → 50 个键）+ dup 1
        // → 全局去重 = 100 + 50 + 1 = 151
        int global = wm.countDistinctVoters(t, Arrays.asList("name", "score", "dup"));
        assertEquals(151, global);

        // 全部为同一值的两列：全局投票者 = 1
        List<Map<String, Object>> same = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("a", "x");
            row.put("b", "x");
            same.add(row);
        }
        assertEquals(1, wm.countDistinctVoters(same, Arrays.asList("a", "b")));
    }

    // ==================== 4. 边界：null 值 / 空列 / 空表 ====================

    @Test
    public void analyzeColumns_toleratesNullValuesAndEmptyInputs() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));

        // 含 null 的稀疏列：非空数与投票者数只统计非 null 值
        List<ColumnAnalysis> analyses = wm.analyzeColumns(table(100, true),
                Collections.singletonList("tag"), PAYLOAD);
        assertEquals(100, analyses.get(0).getNonNullCells());
        assertEquals(100, analyses.get(0).getDistinctVoters());

        // 不存在的列：全 null → 空类型集合、0 计数，不抛异常
        List<ColumnAnalysis> missing = wm.analyzeColumns(table(100, false),
                Collections.singletonList("nonexistent"), PAYLOAD);
        assertEquals(0, missing.get(0).getNonNullCells());
        assertEquals(0, missing.get(0).getDistinctVoters());
        assertTrue(missing.get(0).getSupportedTypes().isEmpty());

        // 空表 / 空列清单 → 空结果不抛异常
        assertTrue(wm.analyzeColumns(new ArrayList<Map<String, Object>>(),
                Collections.singletonList("name"), PAYLOAD).isEmpty());
        assertTrue(wm.analyzeColumns(table(100, false), new ArrayList<String>(), PAYLOAD).isEmpty());

        // 全 null 列同理
        List<Map<String, Object>> allNull = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("x", null);
            allNull.add(row);
        }
        assertEquals(0, wm.countDistinctVoters(allNull, Collections.singletonList("x")));
        assertEquals(0, wm.analyzeColumns(allNull, Collections.singletonList("x"), PAYLOAD)
                .get(0).getNonNullCells());
    }
}
