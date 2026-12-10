package com.xiongx9527.askdata.common.startup;

import com.xiongx9527.askdata.ai.EmbeddingService;
import com.xiongx9527.askdata.common.lock.SingleWorkerGuard;
import com.xiongx9527.askdata.common.util.Rows;
import com.xiongx9527.askdata.datasource.embedding.DatasourceEmbeddingService;
import com.xiongx9527.askdata.terminology.TerminologyRecallService;
import com.xiongx9527.askdata.training.TrainingRecallService;
import javax.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * 启动期向量回填（对齐 SQLBot {@code main.py} 的三个 {@code init_*_embedding_data}）。
 *
 * <p><b>回填对象</b>：术语（父术语与同义词）、SQL 示例、表、数据源。向量只存在在线库，
 * DB 的 embedding 列不再写入，因此不能靠「列值为空」挑选记录——启动回填按范围全量重算，
 * upsert 以记录 id 为 point id，重复写入即覆盖。</p>
 *
 * <p><b>集群内只执行一次</b>：由 {@link SingleWorkerGuard} 保证（单次尝试、不重试；
 * 未获得守卫的实例跳过）。应用关闭时释放守卫。</p>
 *
 * <p><b>降级</b>：无可用在线 embedding 模型时整体跳过；
 * 单类回填失败只记日志，不影响问数主链路可用性。</p>
 */
@Component
public class EmbeddingBackfillRunner {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingBackfillRunner.class);

    private final EmbeddingService embeddingService;

    private final TerminologyRecallService terminologyRecallService;

    private final TrainingRecallService trainingRecallService;

    private final DatasourceEmbeddingService datasourceEmbeddingService;

    private final SingleWorkerGuard singleWorkerGuard;

    private final JdbcTemplate jdbc;

    /** 回填开关（{@code askdata.embedding.backfill-enabled}，缺省开启）。 */
    private final boolean enabled;

    /** 启动后延迟多久再回填：给首轮在线问数让出 embedding 服务（毫秒，缺省 15s）。 */
    @Value("${askdata.embedding.backfill-delay-ms:60000}")
    private long backfillDelayMs = 60000L;

    /** 每条 embed 后的节流间隔：让在线请求能插入 embedding 服务（毫秒，缺省 200）。 */
    @Value("${askdata.embedding.backfill-throttle-ms:500}")
    private long backfillThrottleMs = 500L;

    /** 在线请求标记：回填逐条 embed 前检查，有活跃请求则暂停避让。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.xiongx9527.askdata.common.util.OnlineRequestTracker onlineRequestTracker;

    /** 向量任务协调器：与手动重建互斥，避免两者并发回填。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.xiongx9527.askdata.common.lock.EmbeddingJobCoordinator jobCoordinator;

    public EmbeddingBackfillRunner(EmbeddingService embeddingService,
                                   TerminologyRecallService terminologyRecallService,
                                   TrainingRecallService trainingRecallService,
                                   DatasourceEmbeddingService datasourceEmbeddingService,
                                   SingleWorkerGuard singleWorkerGuard,
                                   JdbcTemplate jdbc,
                                   @Value("${askdata.embedding.backfill-enabled:true}") boolean enabled) {
        this.embeddingService = embeddingService;
        this.terminologyRecallService = terminologyRecallService;
        this.trainingRecallService = trainingRecallService;
        this.datasourceEmbeddingService = datasourceEmbeddingService;
        this.singleWorkerGuard = singleWorkerGuard;
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    /**
     * 应用就绪后执行回填（对齐 SQLBot lifespan 中的三次回填调用）。
     *
     * <p>用 {@link ApplicationReadyEvent} 而非 {@code @PostConstruct}：此时 Flyway 迁移
     * 已完成（表已建好），且不影响应用启动耗时。</p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!enabled) {
            log.info("向量回填已禁用（askdata.embedding.backfill-enabled=false）");
            return;
        }
        if (!embeddingService.available()) {
            log.info("无可用在线 embedding 模型，跳过启动期向量回填"
                    + "（向量召回降级为词法，问数主链路不受影响）");
            return;
        }
        // 后台延迟执行：启动后首轮问数优先使用 embedding 服务，避免回填抢占导致首问 30s+。
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(Math.max(0L, backfillDelayMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            // 与手动重建互斥：手动重建在跑则跳过；登记 active 后手动重建可请求接管让位。
            if (jobCoordinator != null && !jobCoordinator.tryBeginStartupBackfill()) {
                log.info("手动重建进行中或已有回填在执行，跳过启动期向量回填");
                return;
            }
            if (!singleWorkerGuard.tryAcquire(SingleWorkerGuard.EMBEDDING_BACKFILL_KEY)) {
                log.info("本次启动未获得单 worker 守卫，跳过向量回填（不重试）");
                if (jobCoordinator != null) {
                    jobCoordinator.endStartupBackfill();
                }
                return;
            }
            log.info("启动期向量回填开始（后台延迟 {}ms）：在线向量库（集合前缀 '{}'）",
                    backfillDelayMs, embeddingService.vectorStoreCollectionPrefix());
            try {
                backfillTerminology();
                if (yieldIfTakeover()) return;
                backfillTraining();
                if (yieldIfTakeover()) return;
                backfillTables(null, () -> jobCoordinator != null && jobCoordinator.isTakeoverRequested(), null);
                if (yieldIfTakeover()) return;
                backfillDatasources(null, () -> jobCoordinator != null && jobCoordinator.isTakeoverRequested(), null);
            } catch (Exception e) {
                log.warn("启动期向量回填异常（不影响问数主链路）: {}", e.getMessage());
            } finally {
                if (jobCoordinator != null) {
                    jobCoordinator.endStartupBackfill();
                }
            }
        }, "askdata-embedding-backfill");
        worker.setDaemon(true);
        worker.start();
    }

    /** 释放守卫（应用关闭时）。 */
    @javax.annotation.PreDestroy
    public void release() {
        singleWorkerGuard.release(SingleWorkerGuard.EMBEDDING_BACKFILL_KEY);
    }

    // ------------------------------------------------------------------
    // 四类回填
    // ------------------------------------------------------------------

    /** 重建入口：按工作空间对四类向量做全量强制重算（忽略「向量为空」过滤）。 */
    public int rebuildWorkspace(long oid) {
        return rebuildWorkspace(oid, null, null);
    }

    /**
     * 重建入口（可中断）：在四个子步骤之间以及逐条 embed 的循环内轮询 {@code stopRequested}，
     * 使「停止 / 取消重建」能在一两条向量（约 1s）内生效，而不必等整个工作空间跑完。
     */
    public int rebuildWorkspace(long oid, BooleanSupplier stopRequested, IntConsumer onProgress) {
        int count = 0;
        if (isStopped(stopRequested)) {
            return count;
        }
        int term = backfillTerminology(oid);
        count += term;
        notifyProgress(onProgress, term);
        if (isStopped(stopRequested)) {
            return count;
        }
        int train = backfillTraining(oid);
        count += train;
        notifyProgress(onProgress, train);
        if (isStopped(stopRequested)) {
            return count;
        }
        count += backfillTables(oid, stopRequested, onProgress);
        if (isStopped(stopRequested)) {
            return count;
        }
        count += backfillDatasources(oid, stopRequested, onProgress);
        return count;
    }

    /** 术语回填：父术语（pid 为空）与同义词（pid 非空）各自的向量。 */
    public int backfillTerminology() {
        return backfillTerminology(null);
    }

    /**
     * 术语回填（可指定工作空间）。
     *
     * @param oid   为 null 时覆盖全部工作空间
     */
    public int backfillTerminology(Long oid) {
        try {
            Object[] args = oid == null ? new Object[0] : new Object[] {oid};
            List<Map<String, Object>> parents = jdbc.queryForList(
                    "SELECT id FROM terminology" + where("pid IS NULL", oid != null), args);
            List<Long> ids = idsOf(parents);
            terminologyRecallService.saveEmbeddings(ids);
            List<Map<String, Object>> children = jdbc.queryForList(
                    "SELECT DISTINCT pid AS id FROM terminology" + where("pid IS NOT NULL", oid != null),
                    args);
            List<Long> childParents = idsOf(children);
            terminologyRecallService.saveEmbeddings(childParents);
            int total = ids.size() + childParents.size();
            if (total > 0) {
                log.info("术语向量回填完成：{} 条", total);
            }
            return total;
        } catch (Exception e) {
            log.info("术语向量回填失败（降级为词法召回）: {}", e.getMessage());
            return 0;
        }
    }

    /** SQL 示例回填。 */
    public int backfillTraining() {
        return backfillTraining(null);
    }

    /** SQL 示例回填（可指定工作空间）。 */
    public int backfillTraining(Long oid) {
        try {
            Object[] args = oid == null ? new Object[0] : new Object[] {oid};
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id FROM data_training" + where(null, oid != null), args);
            List<Long> ids = idsOf(rows);
            trainingRecallService.saveEmbeddings(ids);
            if (!ids.isEmpty()) {
                log.info("SQL 示例向量回填完成：{} 条", ids.size());
            }
            return ids.size();
        } catch (Exception e) {
            log.info("SQL 示例向量回填失败（降级为词法召回）: {}", e.getMessage());
            return 0;
        }
    }

    /** 表向量回填（{@code core_table.table_embedding}）。 */
    public int backfillTables() {
        return backfillTables(null);
    }

    /** 表向量回填（按数据源所属工作空间过滤）。 */
    public int backfillTables(Long oid) {
        return backfillTables(oid, null, null);
    }

    /** 表向量回填（可中断：逐条 embed 前轮询停止信号）。 */
    public int backfillTables(Long oid, BooleanSupplier stopRequested, IntConsumer onProgress) {
        try {
            Object[] args = oid == null ? new Object[0] : new Object[] {oid};
            String dsFilter = oid == null ? null : "t.ds_id IN (SELECT id FROM core_datasource WHERE oid = ?)";
            // 连出 oid/ds_id 用于 payload：重建后所有点都带维度信息，删数据源/空间可按 payload 清理
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT t.id, t.ds_id, d.oid FROM core_table t"
                            + " LEFT JOIN core_datasource d ON d.id = t.ds_id" + where(dsFilter, false), args);
            int count = 0;
            for (Map<String, Object> row : rows) {
                if (isStopped(stopRequested)) {
                    log.info("表向量回填已取消，提前结束（已完成 {} 条）", count);
                    break;
                }
                long id = Rows.lng(row, "id", 0L);
                double[] vector = embeddingService.embed(tableDoc(id));
                java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("ds_id", Rows.lng(row, "ds_id", 0L));
                if (Rows.get(row, "oid") != null) {
                    payload.put("oid", Rows.lng(row, "oid", 0L));
                }
                if (vector != null && embeddingService.writeEmbedding("core_table", id, vector, payload)) {
                    count++;
                    notifyProgress(onProgress, 1);
                }
                throttle();
            }
            if (count > 0) {
                log.info("表向量回填完成：{} 条", count);
            }
            return count;
        } catch (Exception e) {
            log.info("表向量回填失败（降级为词法召回）: {}", e.getMessage());
            return 0;
        }
    }

    /** 数据源向量回填（{@code core_datasource.embedding}）。 */
    public int backfillDatasources() {
        return backfillDatasources(null);
    }

    /** 数据源向量回填（可指定工作空间）。 */
    public int backfillDatasources(Long oid) {
        return backfillDatasources(oid, null, null);
    }

    /** 数据源向量回填（可中断：逐条 embed 前轮询停止信号）。 */
    public int backfillDatasources(Long oid, BooleanSupplier stopRequested, IntConsumer onProgress) {
        try {
            Object[] args = oid == null ? new Object[0] : new Object[] {oid};
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id FROM core_datasource" + where(null, oid != null), args);
            int count = 0;
            for (Map<String, Object> row : rows) {
                if (isStopped(stopRequested)) {
                    log.info("数据源向量回填已取消，提前结束（已完成 {} 条）", count);
                    break;
                }
                long id = Rows.lng(row, "id", 0L);
                datasourceEmbeddingService.saveEmbedding(id);
                count++;
                notifyProgress(onProgress, 1);
                throttle();
            }
            if (count > 0) {
                log.info("数据源向量回填完成：{} 条", count);
            }
            return count;
        } catch (Exception e) {
            log.info("数据源向量回填失败（降级为词法召回）: {}", e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 步骤间隙检查手动重建接管请求；返回 true 表示应让位、结束本次回填。 */
    private boolean yieldIfTakeover() {
        if (jobCoordinator != null && jobCoordinator.isTakeoverRequested()) {
            log.info("启动期向量回填让位于手动重建，提前结束");
            return true;
        }
        return false;
    }

    /**
     * 逐条节流 + 在线避让：有活跃问数请求时暂停回填（最多 60s 防永久阻塞），
     * 否则按固定间隔让出 embedding 服务。根治回填独占导致问数变慢的问题。
     */
    private void throttle() {
        if (onlineRequestTracker != null) {
            int waited = 0;
            // 在线请求活跃时暂停；手动重建请求接管则立即退出避让、尽快让位
            while (waited < 60000
                    && onlineRequestTracker.activeWithin(8000L)
                    && !(jobCoordinator != null && jobCoordinator.isTakeoverRequested())) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                waited += 500;
            }
        }
        if (backfillThrottleMs <= 0) {
            return;
        }
        try {
            Thread.sleep(backfillThrottleMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 表文档（与 SQLBot {@code save_table_embedding} 同构）。 */
    private String tableDoc(long tableId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT table_name, custom_comment, table_comment FROM core_table WHERE id = ?", tableId);
            if (rows.isEmpty()) {
                return "";
            }
            Map<String, Object> table = rows.get(0);
            StringBuilder sb = new StringBuilder();
            sb.append("# Table: ").append(nullToEmpty(Rows.str(table, "table_name")));
            String comment = firstNonEmpty(Rows.str(table, "custom_comment"), Rows.str(table, "table_comment"));
            if (!comment.isEmpty()) {
                sb.append(", ").append(comment);
            }
            sb.append("\n[\n");
            List<Map<String, Object>> fields = jdbc.queryForList(
                    "SELECT field_name, field_type, custom_comment, field_comment FROM core_field "
                            + "WHERE table_id = ? ORDER BY field_index", tableId);
            List<String> parts = new ArrayList<>();
            for (Map<String, Object> field : fields) {
                String fieldComment = firstNonEmpty(Rows.str(field, "custom_comment"),
                        Rows.str(field, "field_comment"));
                if (fieldComment.isEmpty()) {
                    parts.add("(" + nullToEmpty(Rows.str(field, "field_name")) + ":"
                            + nullToEmpty(Rows.str(field, "field_type")) + ")");
                } else {
                    parts.add("(" + nullToEmpty(Rows.str(field, "field_name")) + ":"
                            + nullToEmpty(Rows.str(field, "field_type")) + ", " + fieldComment + ")");
                }
            }
            sb.append(String.join(",\n", parts));
            sb.append("\n]\n");
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 回填 / 重建的 WHERE 子句。
     *
     * <p>向量只存在在线库，DB 的 embedding 列不再写入，因此不能再用「{@code embedding IS NULL}」
     * 判断哪些记录缺向量——该列恒为空会把所有记录都当成待回填。这里只按业务条件筛选，
     * 是否重算由调用方（启动回填 / 重建任务）决定。</p>
     *
     * @param extra   附加条件（可为 null）
     * @param withOid 是否追加 {@code oid = ?}（参数由调用方按占位顺序提供）
     */
    private String where(String extra, boolean withOid) {
        List<String> conditions = new ArrayList<>();
        if (extra != null) {
            conditions.add(extra);
        }
        if (withOid) {
            conditions.add("oid = ?");
        }
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    /** 进度回调：null 或增量 <=0 时忽略。 */
    private static void notifyProgress(IntConsumer onProgress, int delta) {
        if (onProgress != null && delta > 0) {
            onProgress.accept(delta);
        }
    }

    /** 停止信号：null 视为不中断。 */
    private static boolean isStopped(BooleanSupplier stopRequested) {
        return stopRequested != null && stopRequested.getAsBoolean();
    }

    private static List<Long> idsOf(List<Map<String, Object>> rows) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            ids.add(Rows.lng(row, "id", 0L));
        }
        return ids;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String firstNonEmpty(String first, String second) {
        if (first != null && !first.trim().isEmpty()) {
            return first.trim();
        }
        if (second != null && !second.trim().isEmpty()) {
            return second.trim();
        }
        return "";
    }
}
