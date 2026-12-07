package io.github.nameof.watermark.core.bit;

import io.github.nameof.watermark.core.WatermarkType;

import java.util.Arrays;

/**
 * 中文文本水印策略 —— 零宽字符嵌入。
 * <p>
 * 原理：在文本的特定位置插入零宽字符（肉眼不可见），用不同零宽字符编码 bit 0/1。
 * <ul>
 *   <li>U+200B (Zero Width Space) → bit 0</li>
 *   <li>U+200C (Zero Width Non-Joiner) → bit 1</li>
 * </ul>
 * 提取时扫描文本中的零宽字符即可还原 bit。
 * </p>
 * <p>
 * 健壮性：零宽字符不影响文本显示和大多数文本处理操作，
 * 即使文本被复制粘贴、数据库导出导入，零宽字符通常也能保留。
 * 需要 MySQL 表/列使用 utf8mb4 编码。
 * </p>
 * <p>
 * 适用场景：中文文本列（姓名、地址等），要求肉眼不可见。
 * </p>
 * <p>
 * <b>只管自己的痕迹</b>：本策略只插入并只清除 U+200B / U+200C 两种字符。其余零宽字符
 * （U+200D ZWJ、U+200E LRM、U+200F RLM）属于正文内容，一律原样保留——早期实现按
 * U+200B..U+200F 整段剥离，会把 {@code 👨‍👩‍👧} 这类 emoji ZWJ 组合序列拆散、
 * 也会抹掉阿拉伯/希伯来文本的双向标记。
 * </p>
 * <p>
 * <b>插入位</b>：在字符簇边界上按密钥+种子取位——按 code point 计算偏移，
 * 跳过 ZWJ 相邻位置、变体选择符、肤色修饰符、组合附加符与旗帜的两个区域指示符之间，
 * 避免把 emoji 组合序列或代理对从中间拆开。
 * </p>
 * <p>
 * <b>已知残留</b>：真实文本里若有 ZWNJ（波斯语、天城文等用它表意），与 bit 1 载体
 * 无法区分，会被当作旧水印清掉。本策略面向中日韩文本，此类文本请勿选入承载列。
 * </p>
 */
public class ChineseTextWatermarkStrategy implements BitCarrierStrategy {

    /** 零宽空格 - 编码 bit 0 */
    private static final char ZWSP = '\u200B';

    /** 零宽非连接符 - 编码 bit 1 */
    private static final char ZWNJ = '\u200C';

    /** 零宽连接符（emoji 组合序列的连接符）—— 属于正文内容，绝不当载体插入或剥离 */
    private static final char ZWJ = '\u200D';

    /** 文本最小长度要求（至少需要几个字符才能嵌入水印） */
    private static final int MIN_LENGTH = 2;

    @Override
    public WatermarkType type() {
        return WatermarkType.BIT_CHINESE_ZERO_WIDTH;
    }

    @Override
    public boolean canWatermark(Object value) {
        // 仅支持字符串类型的文本值：数值等对象被 toString 后插入零宽字符会破坏数据类型完整性
        if (!(value instanceof String)) {
            return false;
        }
        String str = (String) value;
        // 清除已有载体后检查有效长度
        String cleaned = stripCarriers(str);
        return cleaned.length() >= MIN_LENGTH;
    }

    @Override
    public BitEmbedResult embed(Object value, int bit, String secret, long seed) {
        // 前置校验：避免调用方绕过 canWatermark 直接嵌入导致数据被破坏
        if (!canWatermark(value)) {
            return new BitEmbedResult(value, false);
        }
        String str = (String) value;
        // 先清除已有水印字符，避免多次嵌入叠加
        String cleaned = stripCarriers(str);

        // 在安全的字符簇边界里用密钥+种子选一个插入点
        int[] offsets = safeInsertOffsets(cleaned);
        if (offsets.length == 0) {
            return new BitEmbedResult(value, false);
        }
        int offset = offsets[Math.floorMod(hashPosition(secret, seed), offsets.length)];

        // 根据 bit 值选择零宽字符
        char zwChar = (bit == 1) ? ZWNJ : ZWSP;

        StringBuilder sb = new StringBuilder(cleaned.length() + 1);
        sb.append(cleaned, 0, offset).append(zwChar).append(cleaned, offset, cleaned.length());

        return new BitEmbedResult(sb.toString(), true);
    }

    @Override
    public int extract(Object value, String secret, long seed) {
        if (value == null) {
            return -1;
        }
        String str = value.toString();

        // 查找文本中的零宽字符，返回对应的 bit 值
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            if (c == ZWSP) {
                return 0;
            }
            if (c == ZWNJ) {
                return 1;
            }
        }

        return -1; // 未检测到水印字符
    }

    /**
     * 移除本策略插入的载体字符（只有 U+200B / U+200C 两种）。
     * <p>
     * 不能按 U+200B..U+200F 整段剥离：U+200D（ZWJ）是 emoji 组合序列的连接符，
     * U+200E/U+200F 是双向文本标记，都属于正文内容。
     * </p>
     */
    private String stripCarriers(String str) {
        StringBuilder sb = new StringBuilder(str.length());
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            if (c != ZWSP && c != ZWNJ) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 收集所有可安全插入零宽字符的 UTF-16 偏移（按 code point 粒度，含首尾边界）。
     */
    private int[] safeInsertOffsets(String s) {
        int len = s.length();
        int[] buffer = new int[len + 1];
        int count = 0;
        int offset = 0;
        while (offset < len) {
            if (isSafeBoundary(s, offset)) {
                buffer[count++] = offset;
            }
            offset += Character.charCount(s.codePointAt(offset));
        }
        if (isSafeBoundary(s, len)) {
            buffer[count++] = len;
        }
        return Arrays.copyOf(buffer, count);
    }

    /**
     * 判断该偏移能否插入——落在代理对中间、或会拆开组合序列的位置都不行。
     */
    private static boolean isSafeBoundary(String s, int offset) {
        if (offset > 0 && offset < s.length()) {
            int prev = s.codePointBefore(offset);
            int next = s.codePointAt(offset);
            if (prev == ZWJ || next == ZWJ) {
                return false; // 不拆 emoji ZWJ 组合序列
            }
            if (isRegionalIndicator(prev) && isRegionalIndicator(next)) {
                return false; // 不拆旗帜（两个区域指示符）
            }
        }
        if (offset < s.length()) {
            int next = s.codePointAt(offset);
            if (next >= 0xFE00 && next <= 0xFE0F) return false;   // 变体选择符
            if (next >= 0x1F3FB && next <= 0x1F3FF) return false; // 肤色修饰符
            if (next >= 0xE0020 && next <= 0xE007F) return false; // 标签字符（细分旗帜）
            if (next == 0x20E3) return false;                     // 键帽组合符
            int type = Character.getType(next);
            if (type == Character.NON_SPACING_MARK
                    || type == Character.ENCLOSING_MARK
                    || type == Character.COMBINING_SPACING_MARK) {
                return false; // 组合附加符（带音标的文字）
            }
        }
        return true;
    }

    private static boolean isRegionalIndicator(int cp) {
        return cp >= 0x1F1E6 && cp <= 0x1F1FF;
    }

    /**
     * 基于密钥和位置种子计算哈希位置。
     * 使用混合函数确保不同 (secret, seed) 组合产生不同的插入位置。
     */
    private int hashPosition(String secret, long seed) {
        long hash = secret.hashCode();
        hash = hash * 31 + seed;
        hash = (hash ^ (hash >>> 16)) * 0x45D9F3B;
        hash = (hash ^ (hash >>> 16));
        return (int) hash;
    }
}
