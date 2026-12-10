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

    /** 通用查询向量缓存集合后缀（关键词抽取等复用同一机制，与 SQL 缓存隔离）。 */
    private static final String KW_COLLECTION_SUFFIX = "kw_cache";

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
        return collectionOf(COLLECTION_SUFFIX);
    }

    private String collectionOf(String suffix) {
        String prefix = collectionNaming == null ? CollectionNaming.DEFAULT_PREFIX : collectionNaming.prefix();
        return prefix + "-" + suffix;
    }

    /**
     * 通用查询向量缓存查询（SQL 缓存 / 关键词抽取缓存共用）。
     *
     * @param collectionSuffix 集合后缀（如 sql_cache / kw_cache）
     * @param valueKey         payload 中承载缓存值的 key（如 sql / entities）
     * @return 命中的缓存值，未命中/异常返回 null
     */
    public String findValue(String collectionSuffix, long oid, String dsKey, String modelId, String ctxHash,
                            String question, double threshold, long ttlMs, String valueKey) {
        Map<String, String> values = findValues(collectionSuffix, oid, dsKey, modelId, ctxHash,
                question, threshold, ttlMs, valueKey);
        return values == null ? null : values.get(valueKey);
    }

    /**
     * 通用查询向量缓存查询（多值版）：返回命中的全部 valueKey → 值。
     * SQL 缓存用它一次取回 sql / brief / chartType，避免附加产物在命中时丢失。
     */
    public Map<String, String> findValues(String collectionSuffix, long oid, String dsKey, String modelId,
                                          String ctxHash, String question, double threshold, long ttlMs,
                                          String... valueKeys) {
        if (vectorStore == null || embeddingService == null || question == null || question.trim().isEmpty()) {
            return null;
        }
        try {
            double[] vector = embeddingService.embed(question);
            if (vector == null) {
                return null;
            }
            Filter filter = Filter.builder()
                    .eq("oid", oid)
                    .eq("dsKey", dsKey == null ? "none" : dsKey)
                    .eq("modelId", modelId == null ? "default" : modelId)
                    .eq("ctxHash", ctxHash == null ? "" : ctxHash)
                    .eq("embedTag", embeddingService.embeddingFingerprint())
                    .gt("createdAt", System.currentTimeMillis() - (ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS))
                    .build();
            VectorSearchResult result = vectorStore.search(VectorSearchRequest.builder()
                    .collection(collectionOf(collectionSuffix))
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
            if (meta != null && valueKeys != null && valueKeys.length > 0) {
                Map<String, String> values = new HashMap<String, String>();
                boolean any = false;
                for (String key : valueKeys) {
                    Object v = meta.get(key);
                    if (v != null && !String.valueOf(v).isEmpty()) {
                        values.put(key, String.valueOf(v));
                        any = true;
                    }
                }
                if (any) {
                    log.info("查询向量缓存命中（{}，相似度 {}）: {}",
                            java.util.Arrays.toString(valueKeys),
                            String.format("%.3f", hit.getScore()), meta.get("question"));
                    return values;
                }
            }
        } catch (Exception e) {
            log.info("查询向量缓存查询失败（忽略，走 LLM）: {}", e.getMessage());
        }
        return null;
    }

    /** 通用查询向量缓存回填（与 findValue 配套）。 */
    public void saveValue(String collectionSuffix, long oid, String dsKey, String modelId, String ctxHash,
                          String question, String value, String valueKey) {
        if (value == null || value.isEmpty()) {
            return;
        }
        Map<String, String> values = new HashMap<String, String>();
        values.put(valueKey, value);
        saveValues(collectionSuffix, oid, dsKey, modelId, ctxHash, question, values);
    }

    /** 通用查询向量缓存回填（多值版）：把多个 valueKey → 值一起写入 payload。 */
    public void saveValues(String collectionSuffix, long oid, String dsKey, String modelId, String ctxHash,
                           String question, Map<String, String> values) {
        if (vectorStore == null || embeddingService == null || question == null || question.trim().isEmpty()
                || values == null || values.isEmpty()) {
            return;
        }
        try {
            double[] vector = embeddingService.embed(question);
            if (vector == null) {
                return;
            }
            Map<String, Object> metadata = new HashMap<String, Object>();
            metadata.put("oid", oid);
            metadata.put("dsKey", dsKey == null ? "none" : dsKey);
            metadata.put("modelId", modelId == null ? "default" : modelId);
            metadata.put("ctxHash", ctxHash == null ? "" : ctxHash);
            metadata.put("embedTag", embeddingService.embeddingFingerprint());
            metadata.put("question", question);
            for (Map.Entry<String, String> e : values.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    metadata.put(e.getKey(), e.getValue());
                }
            }
            long now = System.currentTimeMillis();
            metadata.put("createdAt", now);
            metadata.put("dayBucket", new java.text.SimpleDateFormat("yyyy-MM-dd")
                    .format(new java.util.Date(now)));
            String id = "cache-" + UUID.randomUUID().toString();
            String col = collectionOf(collectionSuffix);
            try {
                vectorStore.ensureCollection(col, vector.length);
            } catch (com.xiongx9527.fw.plus.ai.base.store.vector.VectorStorePort.DimensionMismatchException dme) {
                // 换 embedding 模型但未全量重建：旧集合维度不符，drop 后重建（缓存可自愈，不影响问数）
                log.info("查询向量缓存维度不符（模型已切换），重建集合: {} - {}", col, dme.getMessage());
                vectorStore.dropCollection(col);
                vectorStore.ensureCollection(col, vector.length);
            }
            vectorStore.upsert(col, id, vector, metadata);
        } catch (Exception e) {
            log.info("查询向量缓存写入失败（忽略）: {}", e.getMessage());
        }
    }

    /** SQL 缓存条目：SQL 本体 + 生成的附加产物（brief / chartType）。 */
    public static final class SqlCacheRecord {
        public final String sql;
        public final String brief;
        public final String chartType;

        public SqlCacheRecord(String sql, String brief, String chartType) {
            this.sql = sql;
            this.brief = brief;
            this.chartType = chartType;
        }
    }

    /**
     * 查缓存：按问题向量最近邻检索，过滤工作空间/数据源/模型/上下文/TTL，
     * 且相似度 ≥ threshold。一次取回 sql / brief / chartType，避免命中时附加产物丢失。
     */
    public SqlCacheRecord findSql(long oid, String datasourceKey, String modelId, String contextHash,
                                  String question, double threshold, long ttlMs) {
        Map<String, String> values = findValues(COLLECTION_SUFFIX, oid, datasourceKey, modelId, contextHash,
                question, threshold, ttlMs, "sql", "brief", "chartType");
        if (values == null) {
            return null;
        }
        String sql = values.get("sql");
        return sql == null || sql.isEmpty() ? null
                : new SqlCacheRecord(sql, values.get("brief"), values.get("chartType"));
    }

    /** 回填：把问题向量 + SQL 及其附加产物 upsert 到向量库。 */
    public void saveSql(long oid, String datasourceKey, String modelId, String contextHash,
                        String question, String sql, String brief, String chartType) {
        Map<String, String> values = new HashMap<String, String>();
        values.put("sql", sql);
        if (brief != null && !brief.isEmpty()) {
            values.put("brief", brief);
        }
        if (chartType != null && !chartType.isEmpty()) {
            values.put("chartType", chartType);
        }
        saveValues(COLLECTION_SUFFIX, oid, datasourceKey, modelId, contextHash, question, values);
    }

    /** 兼容旧调用：仅 SQL。 */
    public String find(long oid, String datasourceKey, String modelId, String contextHash,
                       String question, double threshold, long ttlMs) {
        SqlCacheRecord r = findSql(oid, datasourceKey, modelId, contextHash, question, threshold, ttlMs);
        return r == null ? null : r.sql;
    }

    /** 兼容旧调用：仅 SQL。 */
    public void save(long oid, String datasourceKey, String modelId, String contextHash,
                     String question, String sql) {
        saveSql(oid, datasourceKey, modelId, contextHash, question, sql, null, null);
    }

    /** 工作空间删除时清理该空间的全部 SQL 缓存条目（oid 等值删除，下推到 Qdrant）。 */
    public void deleteByWorkspace(long oid) {
        if (vectorStore == null) {
            return;
        }
        try {
            vectorStore.deleteByMetadata(collection(), "oid", oid);
            vectorStore.deleteByMetadata(collectionOf(KW_COLLECTION_SUFFIX), "oid", oid);
            log.info("查询向量缓存清理（工作空间删除）: oid={}", oid);
        } catch (Exception e) {
            log.info("查询向量缓存清理失败（工作空间删除，忽略）: {}", e.getMessage());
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
     * 删除全部查询向量缓存集合（SQL + 关键词）。换 embedding 模型 / 全量重建时调用：
     * 旧向量与新模型语义空间不一致，必须整体作废重建。集合不存在时忽略。
     */
    public void dropCacheCollections() {
        if (vectorStore == null) {
            return;
        }
        for (String suffix : new String[] {COLLECTION_SUFFIX, KW_COLLECTION_SUFFIX}) {
            try {
                vectorStore.dropCollection(collectionOf(suffix));
            } catch (Exception e) {
                log.info("查询向量缓存集合清理失败（忽略）: {} - {}", suffix, e.getMessage());
            }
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
            // 集合不存在时 deleteByMetadata 会报 400（PointsSelector 格式），先判空跳过
            boolean hasSql = vectorStore.collectionDimension(collection()) != null;
            boolean hasKw = vectorStore.collectionDimension(collectionOf(KW_COLLECTION_SUFFIX)) != null;
            if (!hasSql && !hasKw) {
                return true;
            }
            for (int i = 0; i < 365; i++) {
                String day = fmt.format(cal.getTime());
                if (hasSql) {
                    vectorStore.deleteByMetadata(collection(), "dayBucket", day);
                }
                if (hasKw) {
                    vectorStore.deleteByMetadata(collectionOf(KW_COLLECTION_SUFFIX), "dayBucket", day);
                }
                removed++;
                cal.add(java.util.Calendar.DAY_OF_YEAR, -1);
            }
            log.info("查询向量缓存过期清理完成（SQL+关键词，扫描 {} 个日桶，保留 {} 天）", removed, retainDays);
            return true;
        } catch (Exception e) {
            log.info("SQL 向量缓存过期清理失败（忽略）: {}", e.getMessage());
            return false;
        }
    }
}
