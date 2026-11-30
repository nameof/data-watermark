package io.github.nameof.watermark.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 水印操作结果，用于 embed 和 extract 方法的返回值。
 *
 * @param <T> 结果数据类型（embed 时为 {@code List<Map<String,Object>>}，extract 时为 {@link String}）
 */
public class WatermarkResult<T> {

    /** 操作是否成功 */
    private final boolean success;

    /** 结果数据：embed 时为加水印后的表数据，extract 时为还原出的水印字符串 */
    private final T data;

    /** 错误信息（失败时） */
    private final String message;

    /** 水印嵌入/提取涉及的列名列表 */
    private final List<String> watermarkedColumns;

    /** 实际使用的重复因子 */
    private final int repetition;

    /** 使用的水印类型 */
    private WatermarkType watermarkType;

    /** 可嵌入/可提取的总单元格数，-1 表示未计算 */
    private int totalCells = -1;

    /** 成功提取的单元格数，-1 表示未计算 */
    private int validExtractions = -1;

    /** 提取置信度（0-100%），-1 表示未计算 */
    private double confidence = -1;

    /** 每列实际被修改的单元格数（embed 成功时设置；extract 与 Values API 路径不设置，默认空 map） */
    private Map<String, Integer> modifiedCellsByColumn = Collections.emptyMap();

    /** 实际被修改的行数（≥1 列被改的行），-1 表示未计算 */
    private int modifiedRowCount = -1;

    private WatermarkResult(boolean success, T data, String message,
                            List<String> watermarkedColumns, int repetition) {
        this.success = success;
        this.data = data;
        this.message = message;
        this.watermarkedColumns = watermarkedColumns != null
                ? Collections.unmodifiableList(watermarkedColumns)
                : Collections.emptyList();
        this.repetition = repetition;
    }

    /**
     * 创建成功的嵌入结果。
     */
    public static WatermarkResult<List<java.util.Map<String, Object>>> embedSuccess(
            List<java.util.Map<String, Object>> watermarkedTable,
            List<String> watermarkedColumns,
            int repetition) {
        return new WatermarkResult<>(true, watermarkedTable, null, watermarkedColumns, repetition);
    }

    /**
     * 创建成功的提取结果。
     */
    public static WatermarkResult<String> extractSuccess(String payload,
                                                          List<String> watermarkedColumns,
                                                          int repetition) {
        return new WatermarkResult<>(true, payload, null, watermarkedColumns, repetition);
    }

    /**
     * 创建成功的通用结果（支持任意数据类型）。
     *
     * @param data              结果数据
     * @param watermarkedColumns 涉及列名列表
     * @param repetition        重复因子
     * @param <T>               结果数据类型
     * @return 成功的结果
     */
    public static <T> WatermarkResult<T> success(T data, List<String> watermarkedColumns,
                                                  int repetition) {
        return new WatermarkResult<>(true, data, null, watermarkedColumns, repetition);
    }

    /**
     * 创建失败结果。
     */
    public static <T> WatermarkResult<T> failure(String message) {
        return new WatermarkResult<>(false, null, message, null, 0);
    }

    public boolean isSuccess() {
        return success;
    }

    public T getData() {
        return data;
    }

    public String getMessage() {
        return message;
    }

    public List<String> getWatermarkedColumns() {
        return watermarkedColumns;
    }

    public int getRepetition() {
        return repetition;
    }

    // ==================== 水印类型 ====================

    /**
     * 获取使用的水印类型。
     */
    public WatermarkType getWatermarkType() {
        return watermarkType;
    }

    /**
     * 设置水印类型（内部使用）。
     */
    public WatermarkResult<T> setWatermarkType(WatermarkType watermarkType) {
        this.watermarkType = watermarkType;
        return this;
    }

    /**
     * 获取水印模式（从 watermarkType 派生）。
     *
     * @return "bit-level"、"simple" 或 "unknown"
     */
    public String getWatermarkMode() {
        return watermarkType != null ? watermarkType.getMode().name().toLowerCase().replace("_", "-")
                : "unknown";
    }

    // ==================== 报告元数据 ====================

    /**
     * 获取可嵌入/可提取的总单元格数。
     */
    public int getTotalCells() {
        return totalCells;
    }

    /**
     * 设置总单元格数（内部使用）。
     */
    public WatermarkResult<T> setTotalCells(int totalCells) {
        this.totalCells = totalCells;
        return this;
    }

    /**
     * 获取成功提取的单元格数。
     */
    public int getValidExtractions() {
        return validExtractions;
    }

    /**
     * 设置有效提取数（内部使用）。
     */
    public WatermarkResult<T> setValidExtractions(int validExtractions) {
        this.validExtractions = validExtractions;
        return this;
    }

    /**
     * 获取提取置信度（0-100%）。
     *
     * @return 置信度百分比，-1 表示未计算
     */
    public double getConfidence() {
        return confidence;
    }

    /**
     * 设置置信度（内部使用）。
     */
    public WatermarkResult<T> setConfidence(double confidence) {
        this.confidence = confidence;
        return this;
    }

    // ==================== 按列修改统计（embed 路径） ====================

    /**
     * 获取每列实际被修改的单元格数（不可变视图）。
     * <p>仅 embed 成功路径会设置；extract 路径与 Values API 路径返回空 map。</p>
     */
    public Map<String, Integer> getModifiedCellsByColumn() {
        return Collections.unmodifiableMap(modifiedCellsByColumn);
    }

    /**
     * 获取实际被修改的行数（≥1 列被改的行）。
     *
     * @return 修改行数；-1 表示未计算（失败结果、extract 路径、Values API 路径）
     */
    public int getModifiedRowCount() {
        return modifiedRowCount;
    }

    /**
     * 设置按列修改统计（内部使用）。
     */
    public WatermarkResult<T> setModifiedCellsByColumn(Map<String, Integer> cellsByColumn) {
        this.modifiedCellsByColumn = cellsByColumn == null
                ? Collections.<String, Integer>emptyMap()
                : new LinkedHashMap<>(cellsByColumn);
        return this;
    }

    /**
     * 设置实际修改行数（内部使用）。
     */
    public WatermarkResult<T> setModifiedRowCount(int modifiedRowCount) {
        this.modifiedRowCount = modifiedRowCount;
        return this;
    }

    @Override
    public String toString() {
        if (success) {
            return "WatermarkResult{success=true, data=" + data
                    + ", watermarkedColumns=" + watermarkedColumns
                    + ", repetition=" + repetition
                    + ", watermarkType=" + watermarkType + "}";
        } else {
            return "WatermarkResult{success=false, message='" + message + "'}";
        }
    }
}
