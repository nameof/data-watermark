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
     * D12 回归：末位微扰必须"真的写得进去"。
     * <p>{@code 2^53} 之后 double 的整数间距 ≥ 2，±1 会被舍入掉：旧实现下
     * {@code 9007199254740993}（2^53+1）嵌入 bit1 后仍是 {@code …992}，
     * 雪花 ID {@code 1500000000000000123} 会先被 {@code doubleValue()} 挪到 {@code …128}——
     * 既改值又写不进 bit。这类值必须整体拒绝（未嵌入 + 原值不变 + 提取无票）。</p>
     */
    @Test
    public void testValueBeyondDoubleExactIntegerRangeIsRejected() {
        Object[] values = {
                9007199254740993L,          // 2^53 + 1
                -9007199254740993L,
                1500000000000000123L,       // 雪花 ID 形态
                "123456789012345678901234.56" // 放大 100 倍后远超 2^53
        };
        for (Object v : values) {
            assertFalse("[" + v + "] 不应被承载", strategy.canWatermark(v));
            for (int bit = 0; bit <= 1; bit++) {
                BitEmbedResult r = strategy.embed(v, bit, SECRET, 0L);
                assertFalse("[" + v + "] 嵌入 bit " + bit + " 应失败", r.isEmbedded());
                assertEquals("[" + v + "] 必须原样返回", v, r.getValue());
                assertEquals("[" + v + "] 提取应无票", -1, strategy.extract(v, SECRET, 0L));
            }
        }

        // 边界内仍然可用：2^53-1 及其 ±1 都在 double 的连续整数区间里
        long edge = 9007199254740991L;
        assertTrue("2^53-1 应可承载", strategy.canWatermark(edge));
        for (int bit = 0; bit <= 1; bit++) {
            BitEmbedResult r = strategy.embed(edge, bit, SECRET, 0L);
            assertTrue("2^53-1 嵌入 bit " + bit + " 应成功", r.isEmbedded());
            assertEquals("2^53-1 应能取回 bit " + bit, bit, strategy.extract(r.getValue(), SECRET, 0L));
        }
    }

    /**
     * D1 回归：只承载"普通十进制"写法。
     * <p>写回路径是"按原值的小数位数重新格式化"，凡是位数口径失效（科学计数法）、
     * 或写回会丢字符（前导零/正号/负零/空白/十六进制浮点/类型后缀）的写法，
     * 一旦接手就会静默改值或改形态，必须挡在 {@code canWatermark} 之外。</p>
     */
    @Test
    public void testCanWatermarkRejectsNonPlainDecimalNotation() {
        String[] rejected = {
                "1E3", "1.5E2", "1e3", "1E+3", "1E-3",     // 科学计数法：指数会被吞掉
                "0x1p3", "1d", "1f",                        // parseDouble 额外接受的写法
                ".5", "5.",                                 // 缺整数/小数部分，写回会补字符
                "007", "+5", "-0", "-0.00",                 // 前导零 / 正号 / 负零（写回丢字符）
                " 42", "42 ", "\t42",                       // 空白
                "NaN", "Infinity", "-Infinity"              // 非有限值
        };
        for (String s : rejected) {
            assertFalse("不应承载 [" + s + "]", strategy.canWatermark(s));
        }
        // Number 的序列化形态同样受同一口径约束
        assertFalse("Double 1.0E7 的 toString 是科学计数法",
                strategy.canWatermark(1.0E7));
        assertFalse("Float 1.0E7 的 toString 是科学计数法",
                strategy.canWatermark(1.0E7f));
        assertFalse("BigDecimal(\"1E3\") 的 toString 是 \"1E+3\"",
                strategy.canWatermark(new BigDecimal("1E3")));

        // 普通十进制照常承载
        String[] accepted = {"0", "0.5", "-0.5", "9", "-12", "42", "123.45", "10000.00", "3.14159"};
        for (String s : accepted) {
            assertTrue("应承载 [" + s + "]", strategy.canWatermark(s));
        }
        assertTrue("Integer 应承载", strategy.canWatermark(42));
        assertTrue("Double 应承载", strategy.canWatermark(-0.75));
        assertTrue("BigDecimal 应承载", strategy.canWatermark(new BigDecimal("99.99")));
        assertTrue("Long 应承载", strategy.canWatermark(123456789L));
    }

    /**
     * D1 回归：被拒绝的写法必须"原样返回 + 未嵌入 + 提取无票"。
     * <p>旧实现下 {@code "1E3"} 会被写成 {@code "999"/"1001"}（指数丢失 + 数值改变），
     * {@code "1.5E2"} 变成 {@code "150.001"} 之类。</p>
     */
    @Test
    public void testNonPlainDecimalValueIsNeverModified() {
        Object[] values = {"1E3", "1.5E2", "1e3", "0x1p3", "1d", "007", "+5", " 42 ",
                Double.valueOf(1.0E7)};
        for (Object v : values) {
            for (int bit = 0; bit <= 1; bit++) {
                BitEmbedResult r = strategy.embed(v, bit, SECRET, 0L);
                assertFalse("[" + v + "] 不应被嵌入", r.isEmbedded());
                assertEquals("[" + v + "] 必须原样返回", v, r.getValue());
                assertEquals("[" + v + "] 提取应无票", -1, strategy.extract(v, SECRET, 0L));
            }
        }
    }

    /**
     * 写回形态不变：普通十进制嵌入后仍是同样的小数位数，且数值差不超过 1 个最小精度单位——
     * 这是"水印"与"改值"的分界线。
     */
    @Test
    public void testPlainDecimalWriteBackKeepsNotation() {
        String[] samples = {"0", "7", "-7", "42", "999", "-123", "0.5", "1.25", "-0.05",
                "10000.00", "3.14159", "-999.999"};
        for (String s : samples) {
            for (int bit = 0; bit <= 1; bit++) {
                BitEmbedResult r = strategy.embed(s, bit, SECRET, 3L);
                assertTrue("[" + s + "] 应嵌入成功", r.isEmbedded());
                String out = String.valueOf(r.getValue());
                assertEquals("写回必须保持小数位数: " + s + " → " + out, decimals(s), decimals(out));
                BigDecimal delta = new BigDecimal(out).subtract(new BigDecimal(s)).abs();
                BigDecimal ulp = BigDecimal.ONE.movePointLeft(decimals(s));
                assertTrue("扰动不应超过 1 个最小精度单位: " + s + " → " + out,
                        delta.compareTo(ulp) <= 0);
                assertEquals("应能提取出 bit " + bit, bit, strategy.extract(out, SECRET, 3L));
            }
        }
    }

    private static int decimals(String s) {
        int dot = s.indexOf('.');
        return dot < 0 ? 0 : s.length() - dot - 1;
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
