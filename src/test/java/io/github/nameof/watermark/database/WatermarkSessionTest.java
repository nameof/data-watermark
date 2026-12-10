package io.github.nameof.watermark.database;

import io.github.nameof.watermark.core.WatermarkConfig;
import io.github.nameof.watermark.core.WatermarkType;
import io.github.nameof.watermark.io.TableData;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link WatermarkSession} 与回调版 {@code embed(source, payload, plan, callback)} 的契约测试。
 *
 * <p>覆盖：
 * <ol>
 *   <li>会话与「逐批单块 embed + {@code aggregateEmbed}」统计口径等价</li>
 *   <li>每批返回的 {@code modifiedTable} 可立即写回（拼回全表后仍能提取出载荷）</li>
 *   <li>{@code finish()} 幂等</li>
 *   <li>失败批计入 {@code getFailedBatches()}、不计入聚合</li>
 *   <li>{@code finish()} 之后再 {@code feed} 抛 {@link IllegalStateException}</li>
 *   <li>回调版与手写会话结果一致；回调解构出每批数据与统计</li>
 * </ol>
 */
public class WatermarkSessionTest {

    private static final String PAYLOAD = "secret-payload-2026";
    private static final WatermarkConfig CONFIG = new WatermarkConfig("test-secret");
    private static final List<WatermarkType> SIMPLE_STRATEGIES = Arrays.asList(
        WatermarkType.SIMPLE_SUFFIX_MARKER,
        WatermarkType.SIMPLE_INVISIBLE_PADDING
    );

    // ----------------------------------------------------------
    // ① 与「逐批 embed + aggregateEmbed」等价
    // ----------------------------------------------------------

    @Test
    public void session_equalsManualBatchLoopOnAllStatistics() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        List<TableData> chunks = sampleChunks();

        // 参照实现：调用方自己循环 + 聚合
        List<DatabaseEmbedResult> partials = new ArrayList<>();
        for (TableData c : chunks) {
            partials.add(wm.embed(c, PAYLOAD, simplePlan()));
        }
        DatabaseEmbedResult expected = DatabaseWatermarker.aggregateEmbed(partials);

        // 被测实现：会话
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());
        for (TableData c : chunks) {
            session.feed(c);
        }
        DatabaseEmbedResult actual = session.finish();

        assertEquals("chunksProcessed", expected.getChunksProcessed(), actual.getChunksProcessed());
        assertEquals("rowsModified", expected.getRowsModified(), actual.getRowsModified());
        assertEquals("cellsModified", expected.getCellsModified(), actual.getCellsModified());
        assertEquals("modifiedRowCount", expected.getModifiedRowCount(), actual.getModifiedRowCount());
        assertEquals("involvedColumns", expected.getInvolvedColumns(), actual.getInvolvedColumns());
        assertEquals("strategyUsage", expected.getStrategyUsage(), actual.getStrategyUsage());
        assertEquals("cellsModifiedByColumn",
            expected.getCellsModifiedByColumn(), actual.getCellsModifiedByColumn());
        assertEquals("failedChunks", expected.getFailedChunks(), actual.getFailedChunks());

        assertEquals("聚合结果不含合并表", null, actual.getModifiedTable());
        assertEquals(3, session.getBatchesFed());
        assertEquals(0, session.getFailedBatches());
    }

    // ----------------------------------------------------------
    // ② 逐批写回：每批都能拿到可写回的数据
    // ----------------------------------------------------------

    @Test
    public void session_eachBatchIsImmediatelyWritable_andPayloadRoundTrips() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());

        // 模拟 dbmask 管道：读完一块立刻写回，同时把写回后的行攒起来供后续提取
        List<Map<String, Object>> writtenRows = new ArrayList<>();
        int batches = 0;
        for (TableData chunk : sampleChunks()) {
            DatabaseEmbedResult batch = session.feed(chunk);
            TableData modified = batch.getModifiedTable();
            assertNotNull("成功批必须给出 modifiedTable", modified);
            assertTrue("成功批应修改了单元格: " + batch, batch.getCellsModified() > 0);
            assertEquals("单批的 chunksProcessed 恒为 1", 1, batch.getChunksProcessed());
            writtenRows.addAll(modified.getRows());
            batches++;
        }
        session.finish();

        assertEquals(3, batches);
        assertEquals("写回行数应等于全部行", 13, writtenRows.size());

        // 拼回全表后提取（等价于从 DB 重新读回所有行）
        TableData reassembled = new TableData("test", Arrays.asList("name", "city"), writtenRows);
        DatabaseExtractResult extracted = wm.extract(reassembled);
        assertTrue("从逐批写回的数据应能提取载荷: " + extracted, extracted.getPayload().isPresent());
        assertEquals(PAYLOAD, extracted.getPayload().get());
    }

    // ----------------------------------------------------------
    // ③ finish 幂等
    // ----------------------------------------------------------

    @Test
    public void session_finish_isIdempotent() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());
        for (TableData chunk : sampleChunks()) {
            session.feed(chunk);
        }

        DatabaseEmbedResult first = session.finish();
        DatabaseEmbedResult second = session.finish();

        assertSame("finish() 应返回同一份缓存结果", first, second);
        assertTrue(session.isFinished());
        assertEquals(13, first.getRowsModified());
    }

    // ----------------------------------------------------------
    // ④ 失败批：计数但不入聚合
    // ----------------------------------------------------------

    @Test
    public void session_failedBatch_countedButNotAggregated() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());

        DatabaseEmbedResult ok1 = session.feed(sampleStringTable(5));
        DatabaseEmbedResult ok2 = session.feed(sampleStringTable(5));
        // 纯数值块：simple 策略无可用单元格 → 失败批
        DatabaseEmbedResult failed = session.feed(numericTable(4));

        assertNotNull(ok1.getModifiedTable());
        assertNotNull(ok2.getModifiedTable());
        assertNull("失败批不给出 modifiedTable", failed.getModifiedTable());

        DatabaseEmbedResult total = session.finish();
        assertEquals("失败批不计入 chunksProcessed", 2, total.getChunksProcessed());
        assertEquals("失败批的行不应计入 rowsModified", 10, total.getRowsModified());
        // 失败批不进 partials，但必须能从 finish() 的返回值看出来，否则就是静默漏嵌
        assertEquals("聚合结果必须带上失败批数", 1, total.getFailedChunks());
        assertTrue(total.hasFailures());
        assertEquals(3, session.getBatchesFed());
        assertEquals(1, session.getFailedBatches());
        assertEquals("会话与聚合结果的失败数口径一致",
            session.getFailedBatches(), total.getFailedChunks());
    }

    @Test
    public void session_allBatchesFailed_reportsFailuresEvenWithoutSuccessStats() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());

        session.feed(numericTable(3));
        session.feed(numericTable(2));

        DatabaseEmbedResult total = session.finish();

        assertEquals("没有任何成功批", 0, total.getChunksProcessed());
        assertEquals(0, total.getRowsModified());
        assertEquals("全部失败也必须可见", 2, total.getFailedChunks());
        assertTrue(total.hasFailures());
        assertEquals(2, session.getFailedBatches());
    }

    // ----------------------------------------------------------
    // ⑤ finish 后禁止 feed
    // ----------------------------------------------------------

    @Test
    public void session_feedAfterFinish_throwsIllegalStateException() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());
        session.feed(sampleStringTable(3));
        session.finish();

        try {
            session.feed(sampleStringTable(3));
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("finish"));
        }
    }

    // ----------------------------------------------------------
    // ⑥ 回调版 == 手写会话；回调拿到每批数据与统计
    // ----------------------------------------------------------

    @Test
    public void callbackEmbed_equalsSession_andExposesEachBatch() throws Exception {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);

        WatermarkSession session = wm.newEmbedSession(PAYLOAD, simplePlan());
        for (TableData chunk : sampleChunks()) {
            session.feed(chunk);
        }
        DatabaseEmbedResult expected = session.finish();

        List<DatabaseEmbedResult> batches = new ArrayList<>();
        List<TableData> modified = new ArrayList<>();
        DatabaseEmbedResult actual = wm.embed(new ListChunkSource(sampleChunks()),
            PAYLOAD, simplePlan(), (chunk, batch) -> {
                modified.add(chunk);
                batches.add(batch);
            });

        assertEquals(expected.getChunksProcessed(), actual.getChunksProcessed());
        assertEquals(expected.getRowsModified(), actual.getRowsModified());
        assertEquals(expected.getCellsModified(), actual.getCellsModified());
        assertEquals(expected.getCellsModifiedByColumn(), actual.getCellsModifiedByColumn());
        assertEquals("回调次数应等于块数", 3, modified.size());
        assertEquals(3, batches.size());
        assertNull("聚合结果不含合并表", actual.getModifiedTable());
    }

    @Test
    public void callbackEmbed_callbackException_propagatesAndStopsLoop() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        ListChunkSource source = new ListChunkSource(sampleChunks());
        final int[] calls = {0};

        try {
            wm.embed(source, PAYLOAD, simplePlan(), (chunk, batch) -> {
                calls[0]++;
                throw new IllegalStateException("write-back failed");
            });
            fail("expected IllegalStateException from callback");
        } catch (Exception expected) {
            assertEquals(IllegalStateException.class, expected.getClass());
            assertEquals("首块回调抛异常后应中断循环", 1, calls[0]);
            assertTrue("异常路径也必须 close 数据源", source.closed);
        }
    }

    @Test
    public void newEmbedSession_nullPlan_normalizesToAuto() {
        DatabaseWatermarker wm = new DatabaseWatermarker(CONFIG);
        WatermarkSession session = wm.newEmbedSession(PAYLOAD, null);

        assertTrue(session.getPlan().isAuto());
        assertEquals(PAYLOAD, session.getPayload());
        assertFalse(session.isFinished());
    }

    // ----------------------------------------------------------
    // helpers
    // ----------------------------------------------------------

    private static List<TableData> sampleChunks() {
        return Arrays.asList(
            sampleStringTable(5),
            sampleStringTable(5),
            sampleStringTable(3)
        );
    }

    private static ColumnPlan simplePlan() {
        Map<String, List<WatermarkType>> plan = new LinkedHashMap<>();
        plan.put("name", SIMPLE_STRATEGIES);
        plan.put("city", SIMPLE_STRATEGIES);
        return ColumnPlan.of(plan);
    }

    /** 有足够长度的字符串数据，simple 策略可在每个单元格承载完整载荷 */
    private static TableData sampleStringTable(int rowCount) {
        List<String> cols = Arrays.asList("name", "city");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < rowCount; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", repeat("Person" + i + "_", 5));
            row.put("city", repeat("City" + i + "_", 5));
            rows.add(row);
        }
        return new TableData("test", cols, rows);
    }

    /** 纯数值表：simple 策略无可用单元格，用于构造失败批 */
    private static TableData numericTable(int rowCount) {
        List<String> cols = Arrays.asList("name", "city");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < rowCount; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", i);
            row.put("city", i * 100);
            rows.add(row);
        }
        return new TableData("numeric", cols, rows);
    }

    private static String repeat(String s, int times) {
        StringBuilder sb = new StringBuilder(s.length() * times);
        for (int i = 0; i < times; i++) sb.append(s);
        return sb.toString();
    }

    /** 顺序返回固定块的内存 ChunkSource，记录 close 调用 */
    private static final class ListChunkSource implements ChunkSource {
        private final List<TableData> chunks;
        private int cursor;
        boolean closed;

        ListChunkSource(List<TableData> chunks) {
            this.chunks = chunks;
        }

        @Override
        public boolean hasNext() {
            return cursor < chunks.size();
        }

        @Override
        public TableData nextChunk() {
            if (!hasNext()) throw new IllegalStateException("no more chunks");
            return chunks.get(cursor++);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
