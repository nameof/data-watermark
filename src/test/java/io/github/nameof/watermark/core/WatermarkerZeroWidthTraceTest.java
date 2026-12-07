package io.github.nameof.watermark.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * D3 回归（表级）：零宽水印不应破坏正文里的 ZWJ 组合序列，且稳定键/位槽仍对齐。
 * <p>
 * 覆盖两层：
 * <ul>
 *   <li>{@code ChineseTextWatermarkStrategy} 只剥自己插入的 U+200B/U+200C → emoji 不变形；</li>
 *   <li>{@code Watermarker.stripZeroWidth}（稳定键去痕）保留 U+200D →
 *       嵌入前后键一致，位槽不漂移，提取仍能还原载荷。</li>
 * </ul>
 * 旧实现会在嵌入前把 ZWJ 一并剥掉，因此 {@code contains(FAMILY)} 断言直接失败。
 * </p>
 */
public class WatermarkerZeroWidthTraceTest {

    private static final String SECRET = "zw-trace-secret";

    /** 一家三口（两个 ZWJ 连接三个 emoji） */
    private static final String FAMILY = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";

    private static List<Map<String, Object>> familyTable(int rows) {
        List<Map<String, Object>> table = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("family", "第" + i + "户" + FAMILY);
            table.add(row);
        }
        return table;
    }

    @Test
    public void bitLevel_keepsEmojiIntactAndStillRoundTrips() {
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));
        List<String> columns = Collections.singletonList("family");

        WatermarkResult<List<Map<String, Object>>> embed = wm.embed(
                familyTable(600), columns, "WM",
                Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        assertTrue("嵌入应成功: " + embed.getMessage(), embed.isSuccess());

        for (Map<String, Object> row : embed.getData()) {
            assertTrue("emoji ZWJ 组合序列被拆散: " + row.get("family"),
                    ((String) row.get("family")).contains(FAMILY));
        }

        WatermarkResult<String> extract = wm.extract(embed.getData(), columns);
        assertTrue("提取应成功（说明稳定键与嵌入端一致）: " + extract.getMessage(), extract.isSuccess());
        assertEquals("WM", extract.getData());
        assertEquals(WatermarkType.BIT_CHINESE_ZERO_WIDTH, extract.getWatermarkType());
    }
}
