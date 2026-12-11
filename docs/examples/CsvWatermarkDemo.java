import io.github.nameof.watermark.core.ColumnAnalysis;
import io.github.nameof.watermark.core.WatermarkConfig;
import io.github.nameof.watermark.core.WatermarkResult;
import io.github.nameof.watermark.core.WatermarkType;
import io.github.nameof.watermark.core.Watermarker;
import io.github.nameof.watermark.io.CsvDataSource;
import io.github.nameof.watermark.io.TableData;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * CSV 水印嵌入 / 提取的最小可运行示例。
 *
 * <p>不需要数据库，也不依赖 WatermarkSession。整条链路只有四步：
 * <ol>
 *   <li>CsvDataSource.readTable → TableData</li>
 *   <li>Watermarker.embed(rows, plan, payload) → 新的行列表（原数据不动）</li>
 *   <li>new TableData(表名, 列名, 新行列表) → CsvDataSource.writeTable</li>
 *   <li>下游重新 readTable → Watermarker.extract 取回载荷</li>
 * </ol>
 *
 * <p>运行方式（在项目根目录，先 mvn compile；cmd / PowerShell 下执行）：
 * <pre>
 *   javac -encoding UTF-8 -cp target/classes -d out docs/examples/CsvWatermarkDemo.java
 *   java -Dfile.encoding=UTF-8 -cp "target/classes;out" CsvWatermarkDemo out/csv-data
 * </pre>
 */
public class CsvWatermarkDemo {

    private static final String SECRET = "demo-secret-2026";
    private static final String PAYLOAD = "WM-2026";
    private static final int ROWS = 800;

    public static void main(String[] args) throws Exception {
        File dir = new File(args.length > 0 ? args[0] : "csv-demo");
        dir.mkdirs();
        File input = new File(dir, "employees.csv");
        writeSampleCsv(input);

        CsvDataSource csv = new CsvDataSource(dir.getAbsolutePath());
        Watermarker wm = new Watermarker(new WatermarkConfig(SECRET));

        // ---------- 第 1 步：读 ----------
        TableData table = csv.readTable("employees");
        System.out.println("读入: " + table.getRowCount() + " 行, 列 = " + table.getColumnNames());

        // ---------- 第 2 步：分析（可选，但强烈建议） ----------
        List<String> candidates = Arrays.asList("name", "remark");
        for (ColumnAnalysis ca : wm.analyzeColumns(table.getRows(), candidates, PAYLOAD)) {
            System.out.printf("  列 %-8s 支持=%s 命中中文=%d 独立投票者=%d R=%d%n",
                    ca.getColumn(),
                    ca.getSupportedTypes(),
                    ca.getMatchedCells(WatermarkType.BIT_CHINESE_ZERO_WIDTH),
                    ca.getDistinctVoters(),
                    ca.getRepetitionFor(PAYLOAD.getBytes(StandardCharsets.UTF_8).length));
        }

        // ---------- 第 3 步：嵌入 ----------
        // 计划 = 列名 → 候选策略；null 表示该列自动选择；空列表 = 跳过该列
        Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
        plan.put("name", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));
        plan.put("remark", Collections.singletonList(WatermarkType.BIT_CHINESE_ZERO_WIDTH));

        WatermarkResult<List<Map<String, Object>>> r = wm.embed(table.getRows(), plan, PAYLOAD);
        if (!r.isSuccess()) {
            System.out.println("嵌入失败: " + r.getMessage());
            return;
        }
        // 注意：core 层的 embed 不填 getTotalCells()（恒为 -1），按列统计才是权威口径
        int changed = 0;
        for (int v : r.getModifiedCellsByColumn().values()) changed += v;
        System.out.println("嵌入成功: type=" + r.getWatermarkType()
                + " R=" + r.getRepetition()
                + " 改动格数=" + changed
                + " 按列=" + r.getModifiedCellsByColumn());

        // ---------- 第 4 步：写回 ----------
        // ⚠️ 必须用返回的新行列表构造 TableData；传入的 table 未被修改
        TableData out = new TableData("employees_watermarked", table.getColumnNames(), r.getData());
        csv.writeTable(out, "employees_watermarked");
        System.out.println("已写出: " + new File(dir, "employees_watermarked.csv").getAbsolutePath());

        // ---------- 第 5 步：模拟下游重新读文件并提取 ----------
        TableData reloaded = csv.readTable("employees_watermarked");
        WatermarkResult<String> e = wm.extract(reloaded.getRows(), candidates);
        System.out.println("重新读取: " + reloaded.getRowCount() + " 行");
        System.out.println("提取结果: success=" + e.isSuccess()
                + " payload=" + e.getData()
                + " confidence=" + e.getConfidence()
                + " type=" + e.getWatermarkType());

        // ---------- 顺带看一眼 CSV 往返有没有改值 ----------
        System.out.println("\n--- 往返对比（原文件 vs 水印后文件的第一行数据） ---");
        System.out.println("原文件  : " + firstDataLine(input));
        System.out.println("水印后  : " + firstDataLine(new File(dir, "employees_watermarked.csv")));
    }

    /** 生成 800 行示例数据；empNo/amount 故意用带前导零/两位小数的文本，用来观察 CSV 往返。 */
    private static void writeSampleCsv(File file) throws IOException {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write("empNo,name,dept,amount,remark\n");
            for (int i = 1; i <= ROWS; i++) {
                w.write(String.format("%04d,员工%04d号,研发部,1234.50,备注内容%d%n", i, i, i));
            }
        }
    }

    private static String firstDataLine(File f) throws IOException {
        List<String> lines = java.nio.file.Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
        return lines.size() > 1 ? lines.get(1).replace("\uFEFF", "") : "(空)";
    }
}
