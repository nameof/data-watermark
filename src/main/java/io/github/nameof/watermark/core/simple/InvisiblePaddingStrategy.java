package io.github.nameof.watermark.core.simple;

import io.github.nameof.watermark.core.WatermarkType;

import java.nio.charset.StandardCharsets;

/**
 * 隐形填充策略 —— 在文本末尾追加零宽字符编码的完整载荷。
 * <p>
 * 原理：将载荷字符串的每个字节用零宽字符编码后追加到文本末尾。
 * 肉眼不可见，比 bit-level 简单但健壮性较低。
 * </p>
 * <p>
 * 编码方式：
 * <ul>
 *   <li>每个字节拆为 8 个 bit</li>
 *   <li>bit 0 → U+200B (Zero Width Space)</li>
 *   <li>bit 1 → U+200C (Zero Width Non-Joiner)</li>
 *   <li>末尾追加 U+200D (Zero Width Joiner) 作为终止符</li>
 * </ul>
 * </p>
 * <p>
 * 特点：
 * <ul>
 *   <li>肉眼不可见，隐蔽性较好</li>
 *   <li>实现比 bit-level 简单得多</li>
 *   <li>每个单元格独立携带完整载荷，提取时做多数投票</li>
 *   <li>需要 MySQL 表/列使用 utf8mb4 编码</li>
 * </ul>
 * </p>
 * <p>
 * <b>长度契约（调用方负责）</b>：本策略不感知目标列长度，嵌入后固定增加
 * {@code 8 × payload的UTF-8字节数 + 1} 个字符（payload {@code "WM2026"} → +49 字符，
 * utf8mb4 下约 +147 字节）。调用方应保证目标列有相应余量；贴近列上限的值不要选入
 * simple 策略的承载列，否则写库时会抛 {@code Data truncation}（非严格 sql_mode 下
 * 则是静默截断，水印会丢失）。
 * </p>
 * <p>
 * <b>只管自己的痕迹</b>：载荷是追加在<b>末尾</b>的固定结构
 * {@code (U+200B|U+200C){8×字节数} + U+200D}。因此嵌入前的清理与提取都只认末尾这一串，
 * 不再剥离正文里的其它零宽字符——早期实现按 U+200B..U+200F 整段清空、提取又从
 * "第一个零宽字符"起收集，会把 {@code 👨‍👩‍👧} 这类 emoji ZWJ 组合序列拆散，
 * 且原值中间含真实 ZWJ 时整格读不出载荷。
 * </p>
 */
public class InvisiblePaddingStrategy implements SimpleWatermarkStrategy {

    /** 零宽空格 - 编码 bit 0 */
    private static final char ZWSP = '\u200B';

    /** 零宽非连接符 - 编码 bit 1 */
    private static final char ZWNJ = '\u200C';

    /** 零宽连接符 - 终止符 */
    private static final char ZWJ = '\u200D';

    @Override
    public WatermarkType type() {
        return WatermarkType.SIMPLE_INVISIBLE_PADDING;
    }

    @Override
    public boolean canWatermark(Object value) {
        // 仅支持字符串类型的文本值：数值等对象若被 toString 后追加零宽字符，
        // 会破坏原始数据类型（数字不再是数字），因此必须在类型层拦截。
        if (!(value instanceof String)) {
            return false;
        }
        String str = (String) value;
        // 只剥掉自己追加的尾部载荷，正文内容（含 emoji 的 ZWJ）原样保留
        String cleaned = stripTrailingPayload(str);
        return !cleaned.trim().isEmpty();
    }

    @Override
    public String embed(Object value, String payload, String secret, long seed) {
        // 前置校验：避免调用方绕过 canWatermark 直接嵌入导致数据被破坏
        if (!canWatermark(value)) {
            throw new IllegalArgumentException("值不支持零宽填充水印，仅支持非空文本: " + type());
        }
        String str = (String) value;
        // 先剥掉旧载荷，避免多次嵌入叠加
        str = stripTrailingPayload(str);

        // 将载荷编码为零宽字符序列
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(str);
        for (byte b : bytes) {
            for (int i = 7; i >= 0; i--) {
                int bit = (b >> i) & 1;
                sb.append(bit == 0 ? ZWSP : ZWNJ);
            }
        }
        // 追加终止符
        sb.append(ZWJ);

        return sb.toString();
    }

    @Override
    public String extract(Object value, String secret, long seed) {
        if (value == null) {
            return null;
        }
        String str = value.toString();

        // 载荷在末尾：从后往前找终止符，而不是从"第一个零宽字符"起收集
        // （原值中间可能本来就有真实 ZWJ，那样会整格读不出）
        for (int terminator = str.lastIndexOf(ZWJ); terminator >= 0;
             terminator = str.lastIndexOf(ZWJ, terminator - 1)) {
            int start = terminator;
            while (start > 0 && isBitCarrier(str.charAt(start - 1))) {
                start--;
            }
            int bitCount = terminator - start;
            if (bitCount == 0 || bitCount % 8 != 0) {
                continue; // 不是本策略的载荷结构，继续往前找
            }
            return decode(str, start, terminator);
        }

        return null; // 未检测到本策略的载荷
    }

    /**
     * 从 {@code [start, end)} 的零宽字符序列解码出载荷；长度为 8 的倍数由调用方保证。
     */
    private String decode(String s, int start, int end) {
        int bitCount = end - start;
        byte[] bytes = new byte[bitCount / 8];
        for (int i = 0; i < bytes.length; i++) {
            int b = 0;
            for (int j = 0; j < 8; j++) {
                b = (b << 1) | (s.charAt(start + i * 8 + j) == ZWNJ ? 1 : 0);
            }
            bytes[i] = (byte) b;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static boolean isBitCarrier(char c) {
        return c == ZWSP || c == ZWNJ;
    }

    /**
     * 剥掉字符串<b>末尾</b>由本策略追加的载荷序列（{@code (ZWSP|ZWNJ){8k} + ZWJ}）。
     * <p>
     * 只认末尾结构，不碰正文里其它零宽字符（emoji 的 ZWJ、双向标记等）。
     * 可反复剥离多层（多次嵌入叠加的场景），也供核心层计算稳定键时复用。
     * </p>
     *
     * @param str 输入文本，可为 null
     * @return 去掉尾部载荷后的文本；入参为 null 时返回 null
     */
    public static String stripTrailingPayload(String str) {
        if (str == null) return null;
        String current = str;
        while (true) {
            int end = current.length();
            if (end == 0 || current.charAt(end - 1) != ZWJ) {
                return current;
            }
            int start = end - 1;
            while (start > 0 && isBitCarrier(current.charAt(start - 1))) {
                start--;
            }
            int bitCount = (end - 1) - start;
            if (bitCount == 0 || bitCount % 8 != 0) {
                return current;
            }
            current = current.substring(0, start);
        }
    }
}
