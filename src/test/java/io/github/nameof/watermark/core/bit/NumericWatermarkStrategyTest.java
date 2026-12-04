package io.github.nameof.watermark.core.bit;

import io.github.nameof.watermark.core.WatermarkType;
import org.junit.Test;

import java.math.BigDecimal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * NumericWatermarkStrategy（末位微扰）单元测试。
 * <p>
 * 覆盖：type() 标识、canWatermark 边界、bit 0/1 往返（跨多种数值类型）、
 * 类型保持、扰动幅度上界（±1 个最小精度单位）、负数、确定性与提取的 seed 无关性。
 * </p>
 */
public class NumericWatermarkStrategyTest {

    private static final String SECRET = "numeric-test-secret";
    private final NumericWatermarkStrategy strategy = new NumericWatermarkStrategy();

    @Test
    public void testType() {
        assertEquals(WatermarkType.BIT_NUMERIC_LSB, strategy.type());
    }

    @Test
    public void testCanWatermarkBoundaries() {
        assertFalse("null 不可嵌入", strategy.canWatermark(null));
        assertFalse("非数值字符串不可嵌入", strategy.canWatermark("abc"));
        assertFalse("布尔不可嵌入", strategy.canWatermark(true));
        assertTrue("Integer 可嵌入", strategy.canWatermark(42));
        assertTrue("Double 可嵌入", strategy.canWatermark(3.14));
        assertTrue("BigDecimal 可嵌入", strategy.canWatermark(new BigDecimal("99.99")));
        assertTrue("数值字符串可嵌入", strategy.canWatermark("123.45"));
    }

    /**
     * D2 回归：NaN / ±Infinity 不是可微扰的有限数值，必须挡在 canWatermark 之外。
     * <p>旧实现只判断 {@code Double.parseDouble} 是否成功，于是它们被当作数值嵌入，
     * {@code Math.round(NaN) == 0} 把原值改写成 "0"/"1" 之类的常数。</p>
     */
    @Test
    public void testCanWatermarkRejectsNonFinite() {
        assertFalse("Double.NaN 不可嵌入", strategy.canWatermark(Double.NaN));
        assertFalse("Float.NaN 不可嵌入", strategy.canWatermark(Float.NaN));
        assertFalse("+Infinity 不可嵌入", strategy.canWatermark(Double.POSITIVE_INFINITY));
        assertFalse("-Infinity 不可嵌入", strategy.canWatermark(Double.NEGATIVE_INFINITY));
        assertFalse("文本 \"NaN\" 不可嵌入", strategy.canWatermark("NaN"));
        assertFalse("文本 \"Infinity\" 不可嵌入", strategy.canWatermark("Infinity"));
        assertFalse("文本 \"-Infinity\" 不可嵌入", strategy.canWatermark("-Infinity"));
        // 有限数值不受影响
        assertTrue("有限 Double 仍可嵌入", strategy.canWatermark(3.14));
        assertTrue("Long 仍可嵌入", strategy.canWatermark(0L));
    }

    /**
     * D2 回归：非有限值必须"原样返回 + 未嵌入 + 提取无票（-1）"，一个字节都不能改。
     */
    @Test
    public void testNonFiniteValueIsNeverModified() {
        Object[] values = {Double.NaN, Float.NaN,
                Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                "NaN", "Infinity", "-Infinity"};
        for (Object v : values) {
            for (int bit = 0; bit <= 1; bit++) {
                BitEmbedResult r = strategy.embed(v, bit, SECRET, 0L);
                assertFalse(v + " 嵌入 bit " + bit + " 应失败", r.isEmbedded());
                assertEquals("失败时必须原样返回: " + v, v, r.getValue());
                assertEquals(v + " 提取应视为无票", -1, strategy.extract(v, SECRET, 0L));
            }
        }
    }

    /**
     * 同类收口：有限值 + 极高精度放大后溢出 long 时，{@code Math.round} 会饱和成
     * {@code Long.MAX_VALUE}（同样是静默改值），应报告未嵌入而非写坏数据。
     */
    @Test
    public void testOverflowingScaleIsReportedAsNotEmbedded() {
        String huge = "1.7976931348623157E308"; // 精度按小数部分长度算 → 放大 1e21 → 溢出
        BitEmbedResult r = strategy.embed(huge, 1, SECRET, 0L);
        assertFalse("放大后溢出的文本数值应报告未嵌入", r.isEmbedded());
        assertEquals("失败时应原样返回", huge, r.getValue());

        BitEmbedResult rd = strategy.embed(Double.MAX_VALUE, 1, SECRET, 0L);
        assertFalse("Double.MAX_VALUE 不应被嵌入", rd.isEmbedded());
        assertEquals("失败时应原样返回", Double.MAX_VALUE, rd.getValue());
    }

    @Test
    public void testEmbedNonNumericFails() {
        BitEmbedResult r = strategy.embed("abc", 1, SECRET, 0L);
        assertFalse("非数值应嵌入失败", r.isEmbedded());
        assertEquals("失败时应返回原值", "abc", r.getValue());
        assertEquals("非数值提取应视为无票（不得抛异常）", -1, strategy.extract("abc", SECRET, 0L));
    }

    @Test
    public void testRoundtripAcrossTypes() {
        Object[] values = {42, 123456789L, 3.14, "123.45", new BigDecimal("99.99")};
        for (Object v : values) {
            for (int bit = 0; bit <= 1; bit++) {
                BitEmbedResult r = strategy.embed(v, bit, SECRET, 9L);
                assertTrue(v + " 嵌入 bit " + bit + " 应成功", r.isEmbedded());
                assertEquals(v + " 提取应还原 bit " + bit, bit, strategy.extract(r.getValue(), SECRET, 9L));
            }
        }
    }

    @Test
    public void testParityInvariant() {
        // 编码规则：bit 0 → 放大后最低位为偶数；bit 1 → 奇数
        Object[][] cases = {{"123.45", 0}, {"123.45", 1}, {"10000.00", 0}, {"10000.00", 1}};
        for (Object[] c : cases) {
            Object out = strategy.embed(c[0], (Integer) c[1], SECRET, 1L).getValue();
            long scaled = Math.round(Double.parseDouble(out.toString()) * 100);
            assertEquals(c[0] + " 嵌入 bit " + c[1] + " 后末位奇偶性应匹配",
                    (int) (Integer) c[1], (int) (Math.abs(scaled) % 2));
        }
    }

    @Test
    public void testTypePreservation() {
        assertTrue("Integer 应保持 Integer",
                strategy.embed(42, 1, SECRET, 0L).getValue() instanceof Integer);
        assertTrue("Long 应保持 Long",
                strategy.embed(123456789L, 1, SECRET, 0L).getValue() instanceof Long);
        assertTrue("Double 应保持数值类型",
                strategy.embed(3.14, 1, SECRET, 0L).getValue() instanceof Number);
        Object s = strategy.embed("123.45", 1, SECRET, 0L).getValue();
        assertTrue("String 数值应保持 String，实际: " + s.getClass(), s instanceof String);
        assertTrue("小数位应保持 2 位，实际: " + s, ((String) s).matches("\\d+\\.\\d{2}"));
        assertTrue("BigDecimal 应保持 BigDecimal",
                strategy.embed(new BigDecimal("99.99"), 1, SECRET, 0L).getValue() instanceof BigDecimal);
    }

    @Test
    public void testPerturbationIsMinimal() {
        double original = 12345.67;
        for (int bit = 0; bit <= 1; bit++) {
            Object out = strategy.embed(original, bit, SECRET, 1L).getValue();
            // 在整数域比较（放大 100 倍），避免 double 表示误差
            long scaledOriginal = Math.round(original * 100);
            long scaledOut = Math.round(((Number) out).doubleValue() * 100);
            assertTrue("扰动不应超过 1 个最小精度单位，实际 " + Math.abs(scaledOut - scaledOriginal),
                    Math.abs(scaledOut - scaledOriginal) <= 1);
        }
    }

    @Test
    public void testNegativeNumbers() {
        for (int bit = 0; bit <= 1; bit++) {
            BitEmbedResult r = strategy.embed(-55, bit, SECRET, 2L);
            assertTrue("负数嵌入 bit " + bit + " 应成功", r.isEmbedded());
            assertEquals("负数提取应还原 bit " + bit, bit, strategy.extract(r.getValue(), SECRET, 2L));
        }
    }

    @Test
    public void testDeterministicAndSeedIndependentExtract() {
        Object a = strategy.embed(777, 1, SECRET, 5L).getValue();
        Object b = strategy.embed(777, 1, SECRET, 5L).getValue();
        assertEquals("相同参数应产生相同结果", a, b);
        // 数值策略的提取基于奇偶性，天然与 seed 无关
        assertEquals(1, strategy.extract(a, SECRET, 12345L));
    }
}
