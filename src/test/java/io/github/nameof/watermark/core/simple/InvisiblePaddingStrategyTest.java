package io.github.nameof.watermark.core.simple;

import io.github.nameof.watermark.core.WatermarkType;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * InvisiblePaddingStrategy（零宽填充）单元测试 —— 重点覆盖 D3 修复后的两个契约：
 * <ol>
 *   <li><b>只管自己的痕迹</b>：只剥离/识别末尾的 {@code (ZWSP|ZWNJ){8k} + ZWJ}，
 *       正文里的 ZWJ（emoji 组合序列）、双向标记原样保留；</li>
 *   <li><b>提取锚定后缀</b>：载荷追加在末尾，提取从后往前找终止符，
 *       原值中间含真实 ZWJ 时也能读出（旧实现从第一个零宽字符起收集 → 整格读不出）。</li>
 * </ol>
 */
public class InvisiblePaddingStrategyTest {

    private static final String PAYLOAD = "WM2026";
    private static final String SECRET = "padding-test-secret";

    /** 一家三口（两个 ZWJ 连接三个 emoji） */
    private static final String FAMILY = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";

    private final InvisiblePaddingStrategy strategy = new InvisiblePaddingStrategy();

    @Test
    public void testType() {
        assertEquals(WatermarkType.SIMPLE_INVISIBLE_PADDING, strategy.type());
    }

    @Test
    public void testEmojiZwjSequenceSurvivesEmbedding() {
        String embedded = strategy.embed(FAMILY, PAYLOAD, SECRET, 1L);

        assertEquals("原值的 2 个 ZWJ + 1 个终止符，共 3 个", 3, countZwj(embedded));
        assertEquals("除载荷外应与原值完全一致", FAMILY, InvisiblePaddingStrategy.stripTrailingPayload(embedded));
        assertEquals("提取应还原载荷", PAYLOAD, strategy.extract(embedded, SECRET, 1L));
    }

    @Test
    public void testExtractAnchorsAtSuffix() {
        // 原值中间本就含真实 ZWJ（旧实现会在这里 break，整格读不出）
        String value = "客服\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67组";
        String embedded = strategy.embed(value, PAYLOAD, SECRET, 2L);

        assertEquals("载荷在末尾，提取不应被正文里的 ZWJ 打断", PAYLOAD, strategy.extract(embedded, SECRET, 2L));
        assertEquals("正文两端的 ZWJ 必须保留", 2, countZwj(embedded) - 1);
    }

    @Test
    public void testReEmbedReplacesPayloadInsteadOfStacking() {
        String first = strategy.embed(FAMILY, "OLD", SECRET, 3L);
        String second = strategy.embed(first, PAYLOAD, SECRET, 3L);

        assertEquals("重埋应覆盖旧载荷", PAYLOAD, strategy.extract(second, SECRET, 3L));
        assertEquals("重埋不应叠加载荷（仍是 2 个正文 ZWJ + 1 个终止符）", 3, countZwj(second));
        assertEquals(FAMILY, InvisiblePaddingStrategy.stripTrailingPayload(second));
    }

    @Test
    public void testPlainEmojiWithoutPayloadIsNotDetected() {
        assertNull("纯正文的 emoji 不应被误判为本策略载荷", strategy.extract(FAMILY, SECRET, 0L));
        // 正文 ZWJ 之前的载体数不满足 8 的倍数
        assertNull("结构不完整时不应给出载荷", strategy.extract(FAMILY + "\u200B", SECRET, 0L));
    }

    @Test
    public void testCanWatermarkIgnoresOnlyOwnPayload() {
        String embedded = strategy.embed(FAMILY, PAYLOAD, SECRET, 1L);
        assertTrue("带载荷的正文仍可嵌入（幂等）", strategy.canWatermark(embedded));
        assertTrue("含正文 ZWJ 的文本可嵌入", strategy.canWatermark(FAMILY));

        String payloadOnly = embedded.substring(FAMILY.length());
        assertFalse("只有载荷、没有正文 → 不可嵌入", strategy.canWatermark(payloadOnly));
    }

    private static int countZwj(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\u200D') n++;
        }
        return n;
    }
}
