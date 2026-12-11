package io.github.nameof.watermark.io;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * CSV 数据源实现。
 * <p>
 * 使用纯 Java IO 读写 CSV 文件，不依赖第三方库。解析按 <b>RFC 4180 记录</b>进行，
 * 而不是按物理行：引号内的逗号、换行、转义双引号（{@code ""}）都会被正确还原。
 * 写入时使用 UTF-8 with BOM，兼容 Excel 打开中文内容。
 * </p>
 *
 * <h3>往返契约（读 → 写 应得到等价内容）</h3>
 * <ul>
 *   <li><b>不做 trim</b>：字段内容原样保留，包括首尾空格。手工编辑的文件若在分隔符后
 *       加了格式空格（{@code a, b}），第二个字段会读成 {@code " b"}——这是 RFC 语义，
 *       不是缺陷；需要清洗请在业务侧处理。</li>
 *   <li><b>数值只在无损时转换</b>：仅当「解析后 {@code toString()} 与原文本完全一致」才
 *       转成 {@link Integer} / {@link Long} / {@link Double}。因此 {@code "007"}、
 *       {@code "1.00"}、{@code "+42"}、{@code "1.5E3"}、超出 double 精度的长小数
 *       一律保持字符串，写回时逐字不变。</li>
 *   <li><b>空行</b>：只有完全空白的物理行（无任何字段内容）会被跳过；仅含空格的字段
 *       是一条正常记录，不会被吞掉。</li>
 *   <li><b>空表</b>：空文件读出 0 列 0 行；「有列无行」的表可以写出（只落表头），
 *       读回列名一致、0 行。</li>
 * </ul>
 *
 * <h3>不支持的场景</h3>
 * <ul>
 *   <li>{@link #readTable(String, String)} 的 WHERE 子句<b>不支持</b>：传入非空条件会抛
 *       {@link UnsupportedOperationException}，而不是静默返回全表（返回全表会让调用方
 *       把整表当成子集处理）。</li>
 *   <li>{@link #createTableLike(String, String)} 只复制表头（CSV 没有独立于表头的结构
 *       定义），不复制数据行。</li>
 * </ul>
 *
 * <h3>已知限制</h3>
 * <ul>
 *   <li>{@code null} 值写为空串，读回是空串 {@code ""}（CSV 无法表达 null）。</li>
 *   <li>整表读入内存；本类不实现 {@code ChunkSource}，超大文件请自行分片或改用数据库源。</li>
 * </ul>
 */
public class CsvDataSource implements DataSource {

    /** UTF-8 BOM */
    private static final char BOM = '\uFEFF';

    /** CSV 文件所在目录 */
    private final String baseDir;

    /**
     * 创建 CSV 数据源。
     *
     * @param baseDir CSV 文件所在目录（读写都在此目录下）
     */
    public CsvDataSource(String baseDir) {
        this.baseDir = baseDir;
    }

    @Override
    public TableData readTable(String tableName) throws Exception {
        return readTable(tableName, null);
    }

    @Override
    public TableData readTable(String tableName, String whereClause) throws Exception {
        // WHERE 无法支持：静默返回全表会被调用方当成"已过滤"，属于静默错误
        if (whereClause != null && !whereClause.trim().isEmpty()) {
            throw new UnsupportedOperationException(
                    "CSV 数据源不支持 WHERE 子句: " + whereClause + "（请先读全表再在业务侧过滤）");
        }

        File file = resolveFile(tableName);
        if (!file.exists()) {
            throw new FileNotFoundException("CSV 文件不存在: " + file.getAbsolutePath());
        }

        List<List<String>> records = readRecords(file, 0);
        if (records.isEmpty()) {
            return new TableData(tableName, new ArrayList<String>(),
                    new ArrayList<Map<String, Object>>());
        }

        List<String> columnNames = records.get(0);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int r = 1; r < records.size(); r++) {
            List<String> values = records.get(r);
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < columnNames.size(); i++) {
                String val = i < values.size() ? values.get(i) : "";
                row.put(columnNames.get(i), tryParseNumber(val));
            }
            rows.add(row);
        }
        return new TableData(tableName, columnNames, rows);
    }

    @Override
    public void writeTable(TableData data, String newTableName) throws Exception {
        if (data == null) {
            throw new IllegalArgumentException("表数据为空");
        }
        List<String> columns = data.getColumnNames();
        if (columns.isEmpty()) {
            // 没有列定义就写不出表头，读回来会变成 0 列——明确拒绝，而不是写一个空文件
            throw new IllegalArgumentException("表数据没有列定义，无法写出 CSV 表头");
        }

        File file = resolveFile(newTableName);
        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            writer.write(BOM);
            writer.write(joinCsvLine(columns));
            writer.newLine();

            // 行数为 0 时只落表头（与「空文件读 0 行」对称）
            for (Map<String, Object> row : data.getRows()) {
                List<String> values = new ArrayList<>();
                for (String col : columns) {
                    Object val = row.get(col);
                    values.add(val != null ? val.toString() : "");
                }
                writer.write(joinCsvLine(values));
                writer.newLine();
            }
        }
    }

    @Override
    public void createTableLike(String sourceTable, String newTable) throws Exception {
        File source = resolveFile(sourceTable);
        if (!source.exists()) {
            throw new FileNotFoundException("CSV 文件不存在: " + source.getAbsolutePath());
        }
        // 只解析第一条记录（表头），不把整表读进内存
        List<List<String>> records = readRecords(source, 1);
        List<String> header = records.isEmpty() ? new ArrayList<String>() : records.get(0);

        File file = resolveFile(newTable);
        try (BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            writer.write(BOM);
            writer.write(joinCsvLine(header));
            writer.newLine();
        }
    }

    @Override
    public void close() throws IOException {
        // CSV 数据源无需关闭
    }

    // ==================== 内部方法 ====================

    /**
     * 根据表名解析为文件路径。
     * 如果 tableName 已包含 .csv 后缀则直接使用，否则追加 .csv。
     */
    private File resolveFile(String tableName) {
        String fileName = tableName.endsWith(".csv") ? tableName : tableName + ".csv";
        return new File(baseDir, fileName);
    }

    /**
     * 解析文件为记录列表（每条记录 = 字段列表）。
     *
     * @param maxRecords 最多解析多少条记录；{@code <= 0} 表示全部
     */
    private List<List<String>> readRecords(File file, int maxRecords) throws IOException {
        try (Reader in = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            return parseRecords(in, maxRecords);
        }
    }

    /**
     * 按 RFC 4180 逐字符解析：引号内可含逗号、换行与 {@code ""} 转义；
     * 只有完全空白的物理行被跳过。
     */
    private List<List<String>> parseRecords(Reader reader, int maxRecords) throws IOException {
        PushbackReader in = reader instanceof PushbackReader
                ? (PushbackReader) reader
                : new PushbackReader(reader, 2);

        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean recordHasContent = false;
        boolean atVeryStart = true;

        int c;
        while ((c = in.read()) != -1) {
            char ch = (char) c;
            if (atVeryStart) {
                atVeryStart = false;
                if (ch == BOM) {
                    continue;
                }
            }

            if (inQuotes) {
                if (ch == '"') {
                    int next = in.read();
                    if (next == '"') {
                        field.append('"');
                    } else {
                        inQuotes = false;
                        if (next != -1) {
                            in.unread(next);
                        }
                    }
                } else {
                    field.append(ch);
                }
                continue;
            }

            switch (ch) {
                case '"':
                    inQuotes = true;
                    recordHasContent = true;
                    break;
                case ',':
                    record.add(field.toString());
                    field.setLength(0);
                    recordHasContent = true;
                    break;
                case '\r': {
                    int next = in.read();
                    if (next != '\n' && next != -1) {
                        in.unread(next);
                    }
                    flushRecord(records, record, field, recordHasContent);
                    record = new ArrayList<>();
                    recordHasContent = false;
                    break;
                }
                case '\n':
                    flushRecord(records, record, field, recordHasContent);
                    record = new ArrayList<>();
                    recordHasContent = false;
                    break;
                default:
                    field.append(ch);
                    recordHasContent = true;
                    break;
            }

            if (maxRecords > 0 && records.size() >= maxRecords) {
                return records;
            }
        }

        // 文件末尾没有换行时，最后一条记录也要收尾
        if (recordHasContent || field.length() > 0 || !record.isEmpty()) {
            flushRecord(records, record, field, true);
        }
        return records;
    }

    /**
     * 收尾一条记录。完全空白的行（无字段内容）直接丢弃，避免把空行当成一行空数据。
     * 注意：{@code record} 会被放进 {@code records}，调用方需重新分配。
     */
    private void flushRecord(List<List<String>> records, List<String> record,
                             StringBuilder field, boolean hasContent) {
        if (!hasContent && record.isEmpty() && field.length() == 0) {
            field.setLength(0);
            return;
        }
        record.add(field.toString());
        field.setLength(0);
        records.add(record);
    }

    /**
     * 将字段列表拼接为 CSV 行。
     * 含逗号、双引号、换行或首尾空白的字段用双引号包裹（首尾空白加引号是为了让
     * 不带 trim 的解析器与 Excel 等工具都能原样保留）。
     */
    private String joinCsvLine(List<String> fields) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) sb.append(',');
            String field = fields.get(i);
            if (needsQuote(field)) {
                sb.append('"').append(field.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(field);
            }
        }
        return sb.toString();
    }

    private boolean needsQuote(String field) {
        if (field.isEmpty()) {
            return false;
        }
        if (Character.isWhitespace(field.charAt(0))
                || Character.isWhitespace(field.charAt(field.length() - 1))) {
            return true;
        }
        return field.indexOf(',') >= 0 || field.indexOf('"') >= 0
                || field.indexOf('\n') >= 0 || field.indexOf('\r') >= 0;
    }

    /**
     * 尝试将字符串解析为数字，<b>仅当解析无损时</b>才转换。
     * <p>
     * 判据：{@code String.valueOf(parsed).equals(value)}。这条判据保证
     * 「读进来 → 写回去」的文本逐字不变，因此前导零（{@code 007}）、尾随零
     * （{@code 1.00}）、正号（{@code +42}）、科学计数法（{@code 1.5E3}）、
     * 超出 double 精度的长小数都会保持字符串。
     * </p>
     */
    private Object tryParseNumber(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        try {
            if (value.indexOf('.') >= 0) {
                double d = Double.parseDouble(value);
                return String.valueOf(d).equals(value) ? (Object) d : value;
            }
            long l = Long.parseLong(value);
            if (!String.valueOf(l).equals(value)) {
                return value;
            }
            if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                return (int) l;
            }
            return l;
        } catch (NumberFormatException e) {
            return value;
        }
    }
}
