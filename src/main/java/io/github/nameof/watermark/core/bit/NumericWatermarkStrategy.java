package io.github.nameof.watermark.core.bit;

import io.github.nameof.watermark.core.WatermarkType;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * 数值水印策略 —— 末位微扰。
 * <p>
 * 原理：对数值的最低有效位进行 ±1 的微调来编码 bit 信息。
 * 修改后的值与原始值在视觉上几乎无差别（差异不超过 1 个最小精度单位）。
 * </p>
 * <p>
 * 编码规则：
 * <ul>
 *   <li>bit 0 → 最低有效位为偶数</li>
 *   <li>bit 1 → 最低有效位为奇数</li>
 * </ul>
 * 例如：123.45 (精度 2 位小数)
 * <ul>
 *   <li>嵌入 bit 0 → 123.44（末位 4，偶数）或 123.46（末位 6，偶数）</li>
 *   <li>嵌入 bit 1 → 123.45（末位 5，奇数）保持不变</li>
 * </ul>
 * </p>
 * <p>
 * 注意：此策略假设数据在 ETL 过程中保持精度不变。
 * 如果数值被四舍五入到更低的精度，水印可能会丢失。
 * </p>
 * <p>
 * <b>只承载"普通十进制"写法</b>（见 {@link #isWatermarkableNumericText(String)}）：<br>
 * 写回路径是"取原值的十进制位数 → 扰动末位 → 按同样位数格式化"，
 * 因此凡是位数无法用 {@code indexOf('.')} 表达、或写回会换一种写法的输入都必须拒绝，
 * 否则就会静默改值/改形态：
 * <ul>
 *   <li>科学计数法 {@code "1E3"}、{@code "1.5E2"}（位数口径失效，指数部分会被吞掉）</li>
 *   <li>{@link Double#parseDouble} 额外接受的 {@code "0x1p3"}、{@code "1d"}、{@code ".5"}、{@code "5."}</li>
 *   <li>前导零 {@code "007"}、正号 {@code "+5"}、负零 {@code "-0"}、带空白 {@code " 42 "}（写回会丢字符）</li>
 *   <li>{@code NaN}／{@code Infinity}（{@code Math.round} 会把它们压成 {@code 0}／{@code Long.MAX_VALUE}）</li>
 *   <li>放大后 ≥ {@code 2^53} 的数值（如雪花 ID {@code 1500000000000000123}）：double 的整数间距
 *       已 ≥ 2，±1 扰动写不进去，等于把值悄悄挪到隔壁</li>
 * </ul>
 * 被拒绝的值由调用方按文本处理（或干脆不嵌入），不会再被本策略改写。
 * </p>
 */
public class NumericWatermarkStrategy implements BitCarrierStrategy {

    /**
     * 可无损承载的十进制写法：可选负号 + 无前导零的整数部分 + 可选小数部分（小数点后必须有数字）。
     */
    private static final java.util.regex.Pattern PLAIN_DECIMAL =
            java.util.regex.Pattern.compile("-?(?:0(?:\\.[0-9]+)?|[1-9][0-9]*(?:\\.[0-9]+)?)");

    /**
     * double 能连续精确表示整数的上界 2^53（含）——超过它，相邻整数的间距 ≥ 2，
     * ±1 的末位微扰在 double 里根本表示不出来。
     */
    private static final double MAX_EXACT_INTEGRAL = 9007199254740992.0; // 2^53

    @Override
    public WatermarkType type() {
        return WatermarkType.BIT_NUMERIC_LSB;
    }

    @Override
    public boolean canWatermark(Object value) {
        if (value == null) {
            return false;
        }
        // Number 与字符串走同一口径：写回统一是"按原值的十进制位数重新格式化"，
        // 因此 Integer/Long/Double/BigDecimal 的值形态同样要能无损承载
        // （Double.toString(1.0E7) = "1.0E7" 这类科学计数法就是不能承载的例子）。
        String text = value.toString();
        if (!isWatermarkableNumericText(text)) {
            return false;
        }
        // 还要能真的写进去：放大后的整数落在 double 的连续整数区间内，±1 才可区分。
        // 大整数（雪花 ID 之类）就是这里被挡下的——否则嵌入会悄悄把 ID 挪到隔壁值。
        return scaleToLong(toDouble(value), Math.pow(10, getPrecision(value))) != null;
    }

    /**
     * 判断文本能否被本策略当作数值安全承载：普通十进制写法 + 有限值 + 写回不丢字符。
     * <p>
     * 与 {@link #canWatermark(Object)} 完全同口径，供 {@code Watermarker} 计算稳定键时复用，
     * 避免"策略把某值当文本没动、稳定键却按数值量化"（或反过来）导致嵌入/提取算出错开的位槽。
     * </p>
     * <p>该判定刻意收得比 {@link Double#parseDouble} 窄：parseDouble 接受的
     * {@code "NaN"}、{@code "Infinity"}、{@code "1E3"}、{@code "0x1p3"}、{@code "1d"}、
     * {@code ".5"} 等写法，本策略都无法保证"扰动末位 + 原样写回"，一律拒绝。</p>
     *
     * @param text 待判定文本
     * @return true 表示可安全嵌入/提取
     */
    public static boolean isWatermarkableNumericText(String text) {
        if (text == null || text.isEmpty() || !PLAIN_DECIMAL.matcher(text).matches()) {
            return false;
        }
        double d;
        try {
            d = Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return false;
        }
        // 超长十进制（几百位数字）会溢出成 Infinity，同样是"改不动、改就坏"的值
        if (!Double.isFinite(d)) {
            return false;
        }
        // 负零（"-0"、"-0.00"）写回时符号会丢（String.valueOf(0L) = "0"），不算无损
        return !(d == 0.0 && text.charAt(0) == '-');
    }

    @Override
    public BitEmbedResult embed(Object value, int bit, String secret, long seed) {
        // 前置校验：避免调用方绕过 canWatermark 直接嵌入，导致 toDouble/parseDouble 抛异常
        if (!canWatermark(value)) {
            return new BitEmbedResult(value, false);
        }
        double num = toDouble(value);
        int precision = getPrecision(value);

        // 将数值放大到整数域操作
        double factor = Math.pow(10, precision);
        Long scaledOrNull = scaleToLong(num, factor);
        if (scaledOrNull == null) {
            return new BitEmbedResult(value, false);
        }
        long scaled = scaledOrNull;

        // 检查最低位奇偶性
        long absScaled = Math.abs(scaled);
        int currentBit = (int) (absScaled % 2);

        if (currentBit != bit) {
            // 需要调整：±1 使最低位匹配
            scaled += (bit == 1) ? 1 : -1;
            // 避免从 0 变成负数等边界情况
            if (scaled < 0 && num >= 0) {
                scaled += 2;
            }
        }

        // 还原为原始精度
        double result = scaled / factor;

        // 保持原始类型
        Object resultValue = preserveType(value, result, precision);

        return new BitEmbedResult(resultValue, true);
    }

    @Override
    public int extract(Object value, String secret, long seed) {
        // NaN / Infinity / 非数值文本一律视为"无票"（返回 -1）：
        // 既避免 toDouble 抛异常穿透调用方，也避免 Math.round(NaN)=0 被当成一票 bit 0。
        if (!canWatermark(value)) {
            return -1;
        }

        double num = toDouble(value);
        int precision = getPrecision(value);

        double factor = Math.pow(10, precision);
        Long scaled = scaleToLong(num, factor);
        // 放大溢出（同 embed 的拒绝条件）：这类值嵌入端本就不会写入，
        // 提取时读到的奇偶性是 Math.round 饱和后的垃圾，不能当票
        if (scaled == null) {
            return -1;
        }

        return (int) (Math.abs(scaled) % 2);
    }

    /**
     * 把数值放大到"最小精度单位"整数域。
     * <p>放大后的整数必须是<b>可精确表示、且 ±1 可区分</b>的：</p>
     * <ul>
     *   <li>超出 {@link #MAX_EXACT_INTEGRAL}（2^53）时，double 的整数间距已 ≥ 2，
     *       ±1 的扰动会被舍入掉 —— 嵌入会"报成功但值没变（或变成隔壁的另一个值）"，
     *       提取自然读不到那一位。</li>
     *   <li>再大还会超出 long，{@link Math#round(double)} 直接饱和成
     *       {@code Long.MAX_VALUE}／{@code Long.MIN_VALUE}，把原值改成荒唐常数。</li>
     * </ul>
     *
     * @return 缩放后的整数；不可信时返回 {@code null}（调用方应视为"不可承载"）
     */
    private static Long scaleToLong(double num, double factor) {
        double scaled = num * factor;
        if (!Double.isFinite(scaled) || Math.abs(scaled) >= MAX_EXACT_INTEGRAL) {
            return null;
        }
        return Math.round(scaled);
    }

    /**
     * 将值转换为 double。
     */
    private double toDouble(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        return Double.parseDouble(value.toString());
    }

    /**
     * 获取数值的小数精度位数。
     */
    private int getPrecision(Object value) {
        String str = value.toString();
        int dotIndex = str.indexOf('.');
        if (dotIndex < 0) {
            return 0; // 整数
        }
        // 保留原始精度（不去零），因为数据库可能保留固定精度
        String decimalPart = str.substring(dotIndex + 1);
        return decimalPart.length();
    }

    /**
     * 尽量保持原始数据类型。
     */
    private Object preserveType(Object original, double result, int precision) {
        if (original instanceof Integer && precision == 0) {
            return (int) Math.round(result);
        }
        if (original instanceof Long && precision == 0) {
            return Math.round(result);
        }
        if (original instanceof Float) {
            return (float) result;
        }
        if (original instanceof Short && precision == 0) {
            return (short) Math.round(result);
        }
        if (original instanceof Byte && precision == 0) {
            return (byte) Math.round(result);
        }
        // 对于 String 类型的数值，保持为 String
        if (original instanceof String) {
            if (precision == 0) {
                return String.valueOf((long) result);
            }
            return String.format(Locale.ROOT, "%." + precision + "f", result);
        }
        // 对于 BigDecimal，保持类型以避免精度丢失
        if (original instanceof BigDecimal) {
            return BigDecimal.valueOf(result).setScale(precision, java.math.RoundingMode.HALF_UP);
        }
        return result;
    }
}
