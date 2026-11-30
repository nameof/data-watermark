package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.WatermarkConfig;
import io.github.nameof.watermark.core.WatermarkType;
import io.github.nameof.watermark.io.TableData;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Database 层列级 API 回归：{@code embed(chunk, payload, ColumnPlan)} /
 * {@code extract(chunk, ColumnPlan)} / 按列修改统计 / 聚合合并。
 */
public class DatabaseWatermarkerPlanTest {

    private static final String PAYLOAD = "WM-2026";
    private static final String SECRET = "db-plan-secret";

    private static TableData table(int rows) {
        List<String> cols = Arrays.asList("name", "email", "tag");
        List<Map<String, Object>> rowsList = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "用户" + i);
            row.put("email", "user" + i + "@example.com");
            row.put("tag", i < 100 ? "标签" + i : null);
            rowsList.add(row);
        }
        return new TableData("plan_test", cols, rowsList);
    }

    private static ColumnPlan plan(Object... kv) {
        Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            @SuppressWarnings("unchecked")
            List<WatermarkType> types = (List<WatermarkType>) kv[i + 1];
            plan.put((String) kv[i], types);
        }
        return ColumnPlan.of(plan);
    }

    // ==================== 1. plan 嵌入 + 按列统计 + 写回数据 ====================

    @Test
    public void embedWithPlan_returnsModifiedTableAndPerColumnStats() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig(SECRET));
        TableData chunk = table(600);

        DatabaseEmbedResult r = wm.embed(chunk, PAYLOAD,
                plan("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                     "tag", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)));

        assertTrue("嵌入应成功", r.getModifiedTable() != null);
        // 按列统计：name 600（bit 全嵌）+ tag 100（非空 cell）
        assertEquals(Integer.valueOf(600), r.getCellsModifiedByColumn().get("name"));
        assertEquals(Integer.valueOf(100), r.getCellsModifiedByColumn().get("tag"));
        assertFalse("计划外列不出现在统计", r.getCellsModifiedByColumn().containsKey("email"));
        // 实际修改行数 600 < rowsModified 旧语义（处理行数 600 相等，但语义不同——用稀疏列验证行级差异）
        assertEquals("实际修改行数 = 有改动的行数", 600, r.getModifiedRowCount());
        assertEquals("rowsModified 保留旧语义 = 处理行数", 600, r.getRowsModified());
        assertEquals("cellsModified = 按列之和", 700, r.getCellsModified());

        // 输入块未被修改（深拷贝语义）；修改后数据在 modifiedTable
        assertFalse("输入块的 tag 不应被原地写入标记",
                chunk.getRows().get(0).get("tag").toString().contains("[::"));
        assertNotNull(r.getModifiedTable().getRows().get(0).get("name"));
        assertEquals("修改后表的行数一致", 600, r.getModifiedTable().getRowCount());

        // plan 提取对称
        DatabaseExtractResult extract = wm.extract(r.getModifiedTable(),
                plan("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                     "tag", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)));
        assertTrue("plan 提取应成功", extract.getPayload().isPresent());
        assertEquals(PAYLOAD, extract.getPayload().orElse(null));
    }

    // ==================== 2. 稀疏列：modifiedRowCount < rowsModified ====================

    @Test
    public void embedWithPlan_sparseColumn_modifiedRowCountLessThanProcessedRows() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig(SECRET));

        DatabaseEmbedResult r = wm.embed(table(600), PAYLOAD,
                plan("tag", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)));

        assertTrue(r.getModifiedTable() != null);
        assertEquals("只有 100 行有实际改动", 100, r.getModifiedRowCount());
        assertEquals("rowsModified 旧语义 = 处理行数（600，含 500 行未修改）", 600, r.getRowsModified());
        assertTrue("真实修改行数应小于处理行数", r.getModifiedRowCount() < r.getRowsModified());
    }

    // ==================== 3. auto plan 等价于旧 embed(chunk, payload) ====================

    @Test
    public void embedWithAutoPlan_equalsLegacyEmbed() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig(SECRET));

        DatabaseEmbedResult legacy = wm.embed(table(600), PAYLOAD);
        DatabaseEmbedResult autoPlan = wm.embed(table(600), PAYLOAD, ColumnPlan.auto());

        assertTrue(legacy.getModifiedTable() != null);
        assertTrue(autoPlan.getModifiedTable() != null);
        assertEquals("两入口产出逐值一致", legacy.getModifiedTable().getRows(),
                autoPlan.getModifiedTable().getRows());
        assertEquals(legacy.getCellsModified(), autoPlan.getCellsModified());
        assertEquals(legacy.getInvolvedColumns(), autoPlan.getInvolvedColumns());
    }

    // ==================== 4. 失败结果：统计归零 ====================

    @Test
    public void embedWithPlan_failureYieldsEmptyStats() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig(SECRET));

        // score 列不存在于表 → 计划列全无值 → 失败
        DatabaseEmbedResult r = wm.embed(table(600), PAYLOAD,
                plan("score", Collections.singletonList(WatermarkType.BIT_NUMERIC_LSB)));
        assertNull("失败无 modifiedTable", r.getModifiedTable());
        assertTrue("失败按列统计为空", r.getCellsModifiedByColumn().isEmpty());
        assertEquals(0, r.getModifiedRowCount());
        assertEquals(0, r.getCellsModified());
    }

    // ==================== 5. aggregate：按列统计跨块求和 ====================

    @Test
    public void aggregate_sumsPerColumnStats() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig(SECRET));

        // 两块：各 600 行（tag 稀疏 100/块）
        DatabaseEmbedResult p1 = wm.embed(table(600), PAYLOAD,
                plan("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                     "tag", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)));
        DatabaseEmbedResult p2 = wm.embed(table(600), PAYLOAD,
                plan("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                     "tag", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)));

        DatabaseEmbedResult total = DatabaseEmbedResult.aggregate(Arrays.asList(p1, p2));

        assertEquals(2, total.getChunksProcessed());
        assertEquals("cellsModified 跨块求和", p1.getCellsModified() + p2.getCellsModified(),
                total.getCellsModified());
        assertEquals("name 按列求和", 1200, total.getCellsModifiedByColumn().get("name").intValue());
        assertEquals("tag 按列求和", 200, total.getCellsModifiedByColumn().get("tag").intValue());
        assertEquals("modifiedRowCount 跨块求和", 1200, total.getModifiedRowCount());
        assertEquals("involvedColumns 并集", 2, total.getInvolvedColumns().size());
        assertNull("聚合结果无 modifiedTable", total.getModifiedTable());

        // 空列表聚合 → 全零
        DatabaseEmbedResult empty = DatabaseEmbedResult.aggregate(
                Collections.<DatabaseEmbedResult>emptyList());
        assertEquals(0, empty.getModifiedRowCount());
        assertTrue(empty.getCellsModifiedByColumn().isEmpty());
    }

    // ==================== 6. extract with ColumnPlan.auto 等价旧路径 ====================

    @Test
    public void extractWithAutoPlan_equalsLegacyExtract() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(new WatermarkConfig(SECRET));
        DatabaseEmbedResult embed = wm.embed(table(600), PAYLOAD,
                plan("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH)));
        assertNotNull(embed.getModifiedTable());

        DatabaseExtractResult legacy = wm.extract(embed.getModifiedTable());
        DatabaseExtractResult auto = wm.extract(embed.getModifiedTable(), ColumnPlan.auto());

        assertEquals(legacy.getPayload(), auto.getPayload());
        assertEquals(legacy.getConfidence(), auto.getConfidence(), 0.0001);
    }
}
