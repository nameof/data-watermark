package io.github.nameof.watermark.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 列级计划 API 回归：{@code embed(table, Map<列,types>, payload)} 与
 * {@code extract(table, Map<列,types>)}。
 *
 * <p>覆盖：计划列隔离性、不匹配列跳过语义、新旧签名等价性、混合 plan（bit+simple）、
 * 计划对称提取、老格式数据兼容、null 值列的逐列自动选择语义。</p>
 */
public class WatermarkerColumnPlanTest {

    private static final String PAYLOAD = "WM-2026";
    private static final String SECRET = "column-plan-secret";
    private static final int ROWS = 600;

    private static List<Map<String, Object>> mixedTable(int rows) {
        List<Map<String, Object>> table = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", "用户" + i);                          // Chinese bit 策略
            row.put("email", "user" + i + "@example.com");        // Latin bit 策略
            row.put("score", 10000 + i);                          // Numeric bit 策略（Number）
            row.put("tag", i < 100 ? "标签" + i : null);           // 稀疏列（bit 容量不足）
            row.put("note", "备注" + i);                           // simple 策略
            table.add(row);
        }
        return table;
    }

    private static Map<String, List<WatermarkType>> plan(Object... kv) {
        Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            String col = (String) kv[i];
            @SuppressWarnings("unchecked")
            List<WatermarkType> types = (List<WatermarkType>) kv[i + 1];
            plan.put(col, types); // 允许 null 值（该列自动选择）
        }
        return plan;
    }

    // ==================== 1. 计划列隔离性 + 按列修改统计 ====================

    @Test
    public void embedPlan_onlyModifiesPlannedColumns() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<Map<String, Object>> table = mixedTable(ROWS);
        Object originalName0 = table.get(0).get("name");

        Map<String, List<WatermarkType>> plan = plan(
                "name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        WatermarkResult<List<Map<String, Object>>> r = wm.embed(table, plan, PAYLOAD);

        assertTrue("嵌入应成功: " + r.getMessage(), r.isSuccess());
        assertEquals(Collections.singleton("name"), r.getModifiedCellsByColumn().keySet());
        assertEquals("按列统计 = name 列全部单元格被修改", ROWS,
                r.getModifiedCellsByColumn().get("name").intValue());
        assertEquals("实际修改行数 = 全部行", ROWS, r.getModifiedRowCount());

        // 计划外的列逐值不变
        List<Map<String, Object>> modified = r.getData();
        for (int i = 0; i < ROWS; i++) {
            assertEquals(table.get(i).get("email"), modified.get(i).get("email"));
            assertEquals(table.get(i).get("score"), modified.get(i).get("score"));
            assertEquals(table.get(i).get("tag"), modified.get(i).get("tag"));
            assertEquals(table.get(i).get("note"), modified.get(i).get("note"));
            assertFalse("name 列应发生变化",
                    Objects.equals(table.get(i).get("name"), modified.get(i).get("name")));
        }
        // 输入不被原地修改（深拷贝语义）
        assertEquals("输入 table 未被修改", originalName0, table.get(0).get("name"));
        assertTrue(wm.extract(modified, plan).isSuccess());
    }

    // ==================== 2. 不匹配列的跳过语义 ====================

    @Test
    public void embedPlan_incompatibleColumnFailsWithNoCells() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));

        // score 列是 Integer，SIMPLE 策略只认非空字符串 → 无可嵌入单元格 → 整体失败
        WatermarkResult<List<Map<String, Object>>> r = wm.embed(mixedTable(ROWS),
                plan("score", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)),
                PAYLOAD);
        assertFalse("无匹配单元格应失败", r.isSuccess());
        assertEquals("没有找到可嵌入水印的单元格", r.getMessage());
        assertTrue("失败结果无按列统计", r.getModifiedCellsByColumn().isEmpty());
        assertEquals(-1, r.getModifiedRowCount());
    }

    // ==================== 3. 新旧签名等价性（显式统一白名单） ====================

    @Test
    public void embedPlan_uniformPlanEqualsLegacyEmbed() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<String> cols = Arrays.asList("name", "email");
        List<WatermarkType> types = Arrays.asList(
                WatermarkType.BIT_CHINESE_ZERO_WIDTH, WatermarkType.BIT_LATIN_HOMOGLYPH);

        List<Map<String, Object>> t1 = mixedTable(ROWS);
        WatermarkResult<List<Map<String, Object>>> legacy = wm.embed(t1, cols, PAYLOAD, types);

        List<Map<String, Object>> t2 = mixedTable(ROWS);
        WatermarkResult<List<Map<String, Object>>> planned =
                wm.embed(t2, plan("name", types, "email", types), PAYLOAD);

        assertTrue(legacy.isSuccess());
        assertTrue(planned.isSuccess());
        assertEquals("两入口产出应逐值一致", legacy.getData(), planned.getData());
        assertEquals(legacy.getWatermarkedColumns(), planned.getWatermarkedColumns());
        assertEquals(legacy.getWatermarkType(), planned.getWatermarkType());
        assertEquals(legacy.getRepetition(), planned.getRepetition());
    }

    // ==================== 4. 混合 plan（bit 列 + simple 列）round-trip ====================

    @Test
    public void embedPlan_mixedBitAndSimpleColumns_roundTrips() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<Map<String, Object>> table = mixedTable(ROWS);

        Map<String, List<WatermarkType>> embedPlan = plan(
                "email", Collections.singletonList(WatermarkType.BIT_LATIN_HOMOGLYPH),
                "name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                "note", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER));
        WatermarkResult<List<Map<String, Object>>> embed = wm.embed(table, embedPlan, PAYLOAD);

        assertTrue("混合 plan 嵌入应成功: " + embed.getMessage(), embed.isSuccess());
        assertEquals("bit + simple 三列都参与", 3, embed.getModifiedCellsByColumn().size());

        WatermarkResult<String> extract = wm.extract(embed.getData(), embedPlan);
        assertTrue("混合 plan 提取应成功: " + extract.getMessage(), extract.isSuccess());
        assertEquals(PAYLOAD, extract.getData());
    }

    // ==================== 5. 计划对称提取 / 错列提取失败 ====================

    @Test
    public void extractPlan_supersetPlanStillExtracts() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        Map<String, List<WatermarkType>> embedPlan = plan(
                "name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        WatermarkResult<List<Map<String, Object>>> embed =
                wm.embed(mixedTable(ROWS), embedPlan, PAYLOAD);
        assertTrue(embed.isSuccess());

        // 提取计划是嵌入计划的超集：追加一个未嵌入水印的 simple 列
        // （simple 痕迹探测对未嵌入列返回 null、不投票，是安全的超集；
        //  注意：bit 列的超集不安全——未嵌入的 bit 列会投 0 票污染多数投票）
        Map<String, List<WatermarkType>> widePlan = plan(
                "name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                "note", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER));
        WatermarkResult<String> r = wm.extract(embed.getData(), widePlan);
        assertTrue("含未嵌入 simple 列的超集计划提取应成功: " + r.getMessage(), r.isSuccess());
        assertEquals(PAYLOAD, r.getData());
    }

    @Test
    public void extractPlan_wrongColumnOnly_fails() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        Map<String, List<WatermarkType>> embedPlan = plan(
                "name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        WatermarkResult<List<Map<String, Object>>> embed =
                wm.embed(mixedTable(ROWS), embedPlan, PAYLOAD);
        assertTrue(embed.isSuccess());

        // 只在"从未嵌入过"的列上找水印 → CRC 校验不通过
        Map<String, List<WatermarkType>> wrongPlan = plan(
                "email", Collections.singletonList(WatermarkType.BIT_LATIN_HOMOGLYPH));
        WatermarkResult<String> r = wm.extract(embed.getData(), wrongPlan);
        assertFalse("错列提取应失败", r.isSuccess());
    }

    // ==================== 6. 老格式数据兼容（新旧 API 互通） ====================

    @Test
    public void legacyEmbed_extractViaPlanPath() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<String> cols = Arrays.asList("name", "email");
        List<WatermarkType> types = Arrays.asList(
                WatermarkType.BIT_CHINESE_ZERO_WIDTH, WatermarkType.BIT_LATIN_HOMOGLYPH);

        // 老签名嵌入 → 新 plan API 提取
        WatermarkResult<List<Map<String, Object>>> embed =
                wm.embed(mixedTable(ROWS), cols, PAYLOAD, types);
        assertTrue(embed.isSuccess());
        WatermarkResult<String> extract = wm.extract(embed.getData(),
                plan("name", types, "email", types));
        assertTrue(extract.isSuccess());
        assertEquals(PAYLOAD, extract.getData());
    }

    @Test
    public void planEmbed_extractViaLegacyPath() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<String> cols = Arrays.asList("name", "email");

        // 新 plan API 嵌入 → 老签名提取
        WatermarkResult<List<Map<String, Object>>> embed = wm.embed(mixedTable(ROWS),
                plan("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                     "email", Collections.singletonList(WatermarkType.BIT_LATIN_HOMOGLYPH)),
                PAYLOAD);
        assertTrue(embed.isSuccess());
        WatermarkResult<String> extract = wm.extract(embed.getData(), cols, null);
        assertTrue("老路径提取 plan 数据应成功: " + extract.getMessage(), extract.isSuccess());
        assertEquals(PAYLOAD, extract.getData());
    }

    // ==================== 7. null 值列 = 逐列自动选择（区别于旧全局自动） ====================

    @Test
    public void embedPlan_nullValueMeansPerColumnAuto() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));

        // 逐列自动：name/email 各 600 独立投票者（R=5，bit 可用）；tag 仅 100（bit 容量不足 → 降级 simple）
        Map<String, List<WatermarkType>> autoPlan = plan("name", null, "email", null, "tag", null);
        WatermarkResult<List<Map<String, Object>>> r = wm.embed(mixedTable(ROWS), autoPlan, PAYLOAD);
        assertTrue("逐列自动嵌入应成功: " + r.getMessage(), r.isSuccess());
        assertEquals("bit 列存在 → 主类型为 bit",
                WatermarkType.BIT_CHINESE_ZERO_WIDTH, r.getWatermarkType());

        // tag 列被降级为 simple：值应带 [:: 标记（标记插入位置随机，用 contains 判断）
        Object tag0 = r.getData().get(0).get("tag");
        assertTrue("tag 列应走 simple（可见标记）",
                tag0.toString().contains("[::"));
        // name 列走 bit：零宽痕迹、无标记
        assertFalse(r.getData().get(0).get("name").toString().contains("[::"));

        // 旧全局自动路径：三列合计投票者远超单列 → 整体走 bit，tag 值也会被 Chinese 策略处理
        // 主类型 = 策略注册序（Numeric→Latin→Chinese）中第一个被收集的 bit 类型 = Latin（email 列）
        List<String> cols = Arrays.asList("name", "email", "tag");
        WatermarkResult<List<Map<String, Object>>> legacyAuto =
                wm.embed(mixedTable(ROWS), cols, PAYLOAD, null);
        assertTrue(legacyAuto.isSuccess());
        assertEquals("全局自动 → bit 模式", WatermarkType.BIT_LATIN_HOMOGLYPH,
                legacyAuto.getWatermarkType());
        assertFalse("全局自动下 tag 也是 bit 痕迹（无可见标记）",
                legacyAuto.getData().get(0).get("tag").toString().contains("[::"));
    }

    // ==================== 8. 边界：空列表跳过、计划全跳过 ====================

    @Test
    public void embedPlan_emptyTypeListSkipsColumn() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));

        // note 列空列表 → 跳过；name 列正常嵌入
        Map<String, List<WatermarkType>> skipPlan = plan(
                "note", Collections.<WatermarkType>emptyList(),
                "name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        WatermarkResult<List<Map<String, Object>>> r = wm.embed(mixedTable(ROWS), skipPlan, PAYLOAD);
        assertTrue("空列表列应被跳过，其余列正常: " + r.getMessage(), r.isSuccess());
        assertFalse("note 列不应参与", r.getModifiedCellsByColumn().containsKey("note"));
        assertTrue(r.getModifiedCellsByColumn().containsKey("name"));

        // 全部列被跳过 → 失败
        Map<String, List<WatermarkType>> allSkip = plan(
                "name", Collections.<WatermarkType>emptyList());
        WatermarkResult<List<Map<String, Object>>> r2 = wm.embed(mixedTable(ROWS), allSkip, PAYLOAD);
        assertFalse(r2.isSuccess());
    }

    // ==================== 9. canWatermarkByColumn：列归属 ====================

    @Test
    public void canWatermarkByColumn_reportsPerColumn() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        Map<String, Set<WatermarkType>> byColumn = wm.canWatermarkByColumn(mixedTable(ROWS),
                Arrays.asList("name", "email", "score", "note", "tag"));

        assertTrue(byColumn.get("name").contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        assertFalse("中文列不含 Latin 类型", byColumn.get("name").contains(WatermarkType.BIT_LATIN_HOMOGLYPH));
        assertTrue(byColumn.get("email").contains(WatermarkType.BIT_LATIN_HOMOGLYPH));
        assertTrue(byColumn.get("score").contains(WatermarkType.BIT_NUMERIC_LSB));
        assertTrue(byColumn.get("note").contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        assertTrue(byColumn.get("note").contains(WatermarkType.SIMPLE_SUFFIX_MARKER));
        assertTrue(byColumn.get("tag").contains(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
    }

    // ==================== 10. 按列修改统计：稀疏列 modifiedRowCount < 处理行数 ====================

    @Test
    public void embedPlan_sparseColumn_statsReflectReality() throws Exception {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        // tag 列只有 100 个非 null 值；simple 每个非空 cell 都承载载荷
        WatermarkResult<List<Map<String, Object>>> r = wm.embed(mixedTable(ROWS),
                plan("tag", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER)),
                PAYLOAD);
        assertTrue("嵌入应成功: " + r.getMessage(), r.isSuccess());
        assertEquals("仅 100 个非空 cell 被修改",
                Integer.valueOf(100), r.getModifiedCellsByColumn().get("tag"));
        assertEquals("实际修改行数 = 100（远小于处理行数 600）", 100, r.getModifiedRowCount());
    }
}
