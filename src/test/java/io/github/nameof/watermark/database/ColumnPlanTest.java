package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.WatermarkType;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * {@link ColumnPlan} 契约测试：auto / of 的校验与不可变性。
 */
public class ColumnPlanTest {

    @Test
    public void auto_isSingletonAndAlwaysAuto() {
        ColumnPlan auto = ColumnPlan.auto();
        assertTrue(auto.isAuto());
        assertSame("auto 应为单例", auto, ColumnPlan.auto());
        assertTrue(auto.columns().isEmpty());
        assertNull("auto 形态 typesFor 恒为 null", auto.typesFor("any"));
        assertNull("auto 形态 asMap 为 null", auto.asMap());
    }

    @Test
    public void of_keepsOrderAndIsImmutable() {
        Map<String, List<WatermarkType>> input = new LinkedHashMap<>();
        input.put("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        input.put("score", Collections.singletonList(WatermarkType.BIT_NUMERIC_LSB));

        ColumnPlan plan = ColumnPlan.of(input);
        assertFalse(plan.isAuto());
        assertEquals(2, plan.columns().size());
        assertEquals("保持插入顺序", "name", plan.columns().iterator().next());
        assertEquals(Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                plan.typesFor("name"));
        assertNull("未列入计划的列返回 null", plan.typesFor("other"));

        // 深拷贝：修改输入不影响计划
        input.put("hack", Collections.singletonList(WatermarkType.SIMPLE_SUFFIX_MARKER));
        assertEquals(2, plan.columns().size());
        // 计划本身不可变
        try {
            plan.asMap().put("hack2", Collections.singletonList(WatermarkType.BIT_LATIN_HOMOGLYPH));
            org.junit.Assert.fail("asMap 应不可变");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
        try {
            plan.typesFor("name").add(WatermarkType.BIT_LATIN_HOMOGLYPH);
            org.junit.Assert.fail("类型列表应不可变");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void of_rejectsNullMap() {
        ColumnPlan.of(null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void of_rejectsEmptyMap() {
        ColumnPlan.of(new LinkedHashMap<String, List<WatermarkType>>());
    }

    @Test(expected = IllegalArgumentException.class)
    public void of_rejectsNullColumnName() {
        Map<String, List<WatermarkType>> input = new LinkedHashMap<>();
        input.put(null, Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        ColumnPlan.of(input);
    }

    @Test(expected = IllegalArgumentException.class)
    public void of_rejectsEmptyTypeList() {
        Map<String, List<WatermarkType>> input = new LinkedHashMap<>();
        input.put("name", Collections.<WatermarkType>emptyList());
        ColumnPlan.of(input);
    }

    @Test(expected = IllegalArgumentException.class)
    public void of_rejectsNullTypeElement() {
        Map<String, List<WatermarkType>> input = new LinkedHashMap<>();
        input.put("name", Collections.singletonList(null));
        ColumnPlan.of(input);
    }
}
