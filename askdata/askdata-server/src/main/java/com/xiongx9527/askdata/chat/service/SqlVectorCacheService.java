package com.xiongx9527.askdata.chat.service;

import com.xiongx9527.askdata.ai.CollectionNaming;
import com.xiongx9527.askdata.ai.EmbeddingService;
import com.xiongx9527.fw.plus.ai.base.store.vector.Filter;
import com.xiongx9527.fw.plus.ai.base.store.vector.ScoredDocument;
import com.xiongx9527.fw.plus.ai.base.store.vector.VectorSearchRequest;
import com.xiongx9527.fw.plus.ai.base.store.vector.VectorSearchResult;
import com.xiongx9527.fw.plus.ai.base.store.vector.VectorStorePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * SQL 生成结果向量缓存（替代 Spring Cache 方案）：
 * 把「问题向量 + 生成的 SQL」直接 upsert 到 Qdrant，查询时按问题向量做最近邻检索，
 * 命中则复用 SQL（跳过 LLM），但 SQL 每次仍实时执行，数据不会有陈旧问题。
 *
 * <p><b>隔离维度</b>：oid（工作空间）+ datasourceKey（数据源）+ modelId + contextHash
 * （system/历史消息的指纹，覆盖权限/schema/术语/提示词），通过 Qdrant payload filter 下推。</p>
 *
 * <p><b>TTL</b>：Qdrant 向量本身无过期时间，用 payload 的 {@code createdAt} 毫秒时间戳 +
 * 查询时 {@code Filter.gt("createdAt", now - ttlMs)} 实现等效 TTL。</p>
 *
 * <p>任何异常（向量库不可用 / embedding 不可用）都返回 null 走正常 LLM 生成，不影响主链路。</p>
 */
@Service
public class SqlVectorCacheService {

    private static final Logger log = LoggerFactory.getLogger(SqlVectorCacheService.class);

    /** 集合名（沿用 CollectionNaming 前缀，与 core_table 等集合并列）。 */
    private static final String COLLECTION_SUFFIX = "sql_cache";

    /** 默认 TTL（毫秒）：5 分钟，与 CacheProperties 缺省 300s 对齐。 */
    private static final long DEFAULT_TTL_MS = 5L * 60L * 1000L;

    private VectorStorePort vectorStore;
    private EmbeddingService embeddingService;
    private CollectionNaming collectionNaming;

    @Autowired(required = false)
    public void setVectorStore(VectorStorePort vectorStore) {
        this.vectorStore = vectorStore;
    }

    @Autowired(required = false)
    public void setEmbeddingService(EmbeddingService embeddingService) {
        this.embeddingService = embeddingService;
    }

    @Autowired(required = false)
    public void setCollectionNaming(CollectionNaming collectionNaming) {
        this.collectionNaming = collectionNaming;
    }

    private String collection() {
        String prefix = collectionNaming == null ? CollectionNaming.DEFAULT_PREFIX : collectionNaming.prefix();
        return prefix + "-" + COLLECTION_SUFFIX;
    }

    /**
     * 查缓存：按问题向量最近邻检索，过滤工作空间/数据源/模型/上下文/TTL，
     * 且相似度 ≥ threshold。命中返回 SQL，否则 null。
     */
    public String find(long oid, String datasourceKey, String modelId, String contextHash,
                       String question, double threshold, long ttlMs) {
        if (vectorStore == null || embeddingService == null || question == null || question.trim().isEmpty()) {
            return null;
        }
        try {
            double[] vector = embeddingService.embed(question);
            if (vector == null) {
                return null; // embedding 不可用 → 退化为不缓存，直接走 LLM
            }
            Filter filter = Filter.builder()
                    .eq("oid", oid)
                    .eq("dsKey", datasourceKey == null ? "none" : datasourceKey)
                    .eq("modelId", modelId == null ? "default" : modelId)
                    .eq("ctxHash", contextHash == null ? "" : contextHash)
                    .gt("createdAt", System.currentTimeMillis() - (ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS))
                    .build();
            VectorSearchResult result = vectorStore.search(VectorSearchRequest.builder()
                    .collection(collection())
                    .vector(vector)
                    .topK(1)
                    .filter(filter)
                    .build());
            if (result == null || result.getHits() == null || result.getHits().isEmpty()) {
                return null;
            }
            ScoredDocument hit = result.getHits().get(0);
            if (hit == null || hit.getScore() < threshold) {
                return null;
            }
            Map<String, Object> meta = hit.getDocument() == null ? null : hit.getDocument().getMetadata();
            String sql = meta == null ? null : (String) meta.get("sql");
            if (sql != null && !sql.isEmpty()) {
                log.info("SQL 向量缓存命中（相似度 {}）: {}", String.format("%.3f", hit.getScore()),
                        meta.get("question"));
                return sql;
            }
        } catch (Exception e) {
            log.info("SQL 向量缓存查询失败（忽略，走 LLM）: {}", e.getMessage());
        }
        return null;
    }

    /** 回填：把问题向量 + 生成的 SQL upsert 到向量库。 */
    public void save(long oid, String datasourceKey, String modelId, String contextHash,
                     String question, String sql) {
        if (vectorStore == null || embeddingService == null || question == null || question.trim().isEmpty()
                || sql == null || sql.isEmpty()) {
            return;
        }
        try {
            double[] vector = embeddingService.embed(question);
            if (vector == null) {
                return;
            }
            Map<String, Object> metadata = new HashMap<String, Object>();
            metadata.put("oid", oid);
            metadata.put("dsKey", datasourceKey == null ? "none" : datasourceKey);
            metadata.put("modelId", modelId == null ? "default" : modelId);
            metadata.put("ctxHash", contextHash == null ? "" : contextHash);
            metadata.put("question", question);
            metadata.put("sql", sql);
            long now = System.currentTimeMillis();
            metadata.put("createdAt", now);
            // 按天分桶：定时任务用 deleteByMetadata 等值删除过期桶（框架原生支持）
            metadata.put("dayBucket", new java.text.SimpleDateFormat("yyyy-MM-dd")
                    .format(new java.util.Date(now)));
            String id = "sqlcache-" + UUID.randomUUID().toString();
            vectorStore.ensureCollection(collection(), vector.length);
            vectorStore.upsert(collection(), id, vector, metadata);
        } catch (Exception e) {
            log.info("SQL 向量缓存写入失败（忽略）: {}", e.getMessage());
        }
    }

    /** 工作空间删除时清理该空间的全部 SQL 缓存条目（oid 等值删除，下推到 Qdrant）。 */
    public void deleteByWorkspace(long oid) {
        if (vectorStore == null) {
            return;
        }
        try {
            vectorStore.deleteByMetadata(collection(), "oid", oid);
            log.info("SQL 向量缓存清理（工作空间删除）: oid={}", oid);
        } catch (Exception e) {
            log.info("SQL 向量缓存清理失败（工作空间删除，忽略）: {}", e.getMessage());
        }
    }

    /** 数据源删除时清理该数据源的全部 SQL 缓存条目（dsKey 等值删除，下推到 Qdrant）。 */
    public void deleteByDatasource(long oid, String datasourceKey) {
        if (vectorStore == null || datasourceKey == null) {
            return;
        }
        try {
            vectorStore.deleteByMetadata(collection(), "dsKey", datasourceKey);
            log.info("SQL 向量缓存清理（数据源删除）: oid={}, dsKey={}", oid, datasourceKey);
        } catch (Exception e) {
            log.info("SQL 向量缓存清理失败（数据源删除，忽略）: {}", e.getMessage());
        }
    }

    /**
     * 清理过期桶：删除 dayBucket 早于「今天 - retainDays」的全部缓存向量。
     * 框架 deleteByMetadata 只支持等值过滤，故按天桶删除（TTL 查询仍用 createdAt 精确过滤）。
     *
     * @param retainDays 保留天数（过期天数 = 今天 - retainDays 之前的所有桶），≤0 不清理
     * @return 是否执行了清理（向量库/embedding 未就绪返回 false）
     */
    public boolean cleanupExpired(int retainDays) {
        if (vectorStore == null || retainDays <= 0) {
            return false;
        }
        try {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd");
            java.util.Calendar cal = java.util.Calendar.getInstance();
            // 从「今天 - retainDays - 1」开始往前删（保留期内的桶不动，边界保守）
            cal.add(java.util.Calendar.DAY_OF_YEAR, -(retainDays + 1));
            int removed = 0;
            // 最多回溯 365 天，避免极端情况下死循环；每天一个桶，量很小
            for (int i = 0; i < 365; i++) {
                vectorStore.deleteByMetadata(collection(), "dayBucket", fmt.format(cal.getTime()));
                removed++;
                cal.add(java.util.Calendar.DAY_OF_YEAR, -1);
            }
            log.info("SQL 向量缓存过期清理完成（扫描 {} 个日桶，保留 {} 天）", removed, retainDays);
            return true;
        } catch (Exception e) {
            log.info("SQL 向量缓存过期清理失败（忽略）: {}", e.getMessage());
            return false;
        }
    }
}
