package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.ColumnAnalysis;
import io.github.nameof.watermark.core.WatermarkType;
import io.github.nameof.watermark.io.TableData;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link TableAnalysis} 行为测试：suggestPlan 启发式、全局投票者口径、列定位。
 */
public class TableAnalysisTest {

    private static final String PAYLOAD = "WM-2026"; // 7 字节

    private static TableData table(int rows, boolean sparseTag) {
        List<String> cols = Arrays.asList("name", "score", "tag");
        List<Map<String, Object>> rowsList = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "用户" + i);
            row.put("score", 10000 + i);
            row.put("tag", sparseTag && i < 100 ? "标签" + i : null);
            rowsList.add(row);
        }
        return new TableData("user_info", cols, rowsList);
    }

    @Test
    public void analyze_exposesPerColumnAndGlobalCapacity() {
        DatabaseWatermarker wm = new DatabaseWatermarker(
                new io.github.nameof.watermark.core.WatermarkConfig("ta-secret"));
        TableAnalysis analysis = wm.analyze(table(600, true), PAYLOAD);

        assertEquals("user_info", analysis.getTableName());
        assertEquals(600, analysis.getRowCount());
        assertEquals(PAYLOAD, analysis.getPayload());
        assertEquals(7, analysis.getPayloadBytes());

        // 逐列：name 600 投票者（列内）
        ColumnAnalysis name = analysis.column("name");
        assertNotNull(name);
        assertEquals(600, name.getDistinctVoters());
        assertEquals("R = 600/(8+12*8) = 5", 5, name.getRepetitionFor(7));

        // 跨列全局去重：name 600 + score 300（量化）+ tag 100，无跨列碰撞
        assertTrue("全局投票者 ≤ 各列之和", analysis.getGlobalDistinctVoters() <= 1000);
        assertTrue("全局投票者 ≥ 单列最大值", analysis.getGlobalDistinctVoters() >= 600);

        // 未分析的列 → null
        assertNull(analysis.column("nonexistent"));
    }

    @Test
    public void suggestPlan_prefersBitWhenCapacitySufficient() {
        DatabaseWatermarker wm = new DatabaseWatermarker(
                new io.github.nameof.watermark.core.WatermarkConfig("ta-secret"));
        TableAnalysis analysis = wm.analyze(table(600, true), PAYLOAD);

        Map<String, List<WatermarkType>> suggestion = analysis.suggestPlan();

        // name：600 投票者，R=5 ≥ minRepetition → 建议 bit
        List<WatermarkType> nameSuggestion = suggestion.get("name");
        assertFalse(nameSuggestion.isEmpty());
        assertTrue(nameSuggestion.contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));

        // score：数值列支持 bit → 也应建议 bit（量化后投票者 300，R=2 <5？）
        // 注意：score 列 600 行连续整数经末位量化 → 300 独立投票者 → R=2 < 5 → 建议为空
        List<WatermarkType> scoreSuggestion = suggestion.get("score");
        assertTrue("score 量化后 R=2 < 5，无 bit 建议，也无 simple 支持 → 空列表",
                scoreSuggestion.isEmpty());

        // tag：仅 100 投票者，bit 容量不足 → 建议 simple 类型（tag 是中文文本）
        List<WatermarkType> tagSuggestion = suggestion.get("tag");
        assertFalse(tagSuggestion.isEmpty());
        assertFalse("容量不足不建议 bit", tagSuggestion.contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        assertTrue(tagSuggestion.contains(WatermarkType.SIMPLE_SUFFIX_MARKER));
    }

    @Test
    public void suggestPlan_bitColumnAlsoOfferedAsSimpleFallback() {
        DatabaseWatermarker wm = new DatabaseWatermarker(
                new io.github.nameof.watermark.core.WatermarkConfig("ta-secret"));
        // 6 字节载荷 → 编码 11 字节 → 88 bit → 槽总数 96；600 投票者 R=6 ≥ 5 → bit 建议
        TableAnalysis analysis = wm.analyze(table(600, false), "WM-26");
        List<WatermarkType> nameSuggestion = analysis.suggestPlan().get("name");
        assertTrue(nameSuggestion.contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        assertFalse("bit 可用时建议里不含 simple",
                nameSuggestion.contains(WatermarkType.SIMPLE_SUFFIX_MARKER));
    }
}
