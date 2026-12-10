package com.xiongx9527.askdata.chat.service;

import com.xiongx9527.askdata.ai.EmbeddingService;
import com.xiongx9527.fw.plus.ai.base.store.vector.Document;
import com.xiongx9527.fw.plus.ai.base.store.vector.ScoredDocument;
import com.xiongx9527.fw.plus.ai.base.store.vector.VectorSearchResult;
import com.xiongx9527.fw.plus.ai.base.store.vector.VectorStorePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import com.xiongx9527.fw.plus.ai.base.store.vector.VectorSearchRequest;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SQL 缓存多值 payload：命中时 sql / brief / chartType 必须一起返回。 */
class SqlVectorCacheMultiValueTest {

    private SqlVectorCacheService cache;
    private VectorStorePort store;
    private EmbeddingService embedding;

    @BeforeEach
    void setUp() {
        cache = new SqlVectorCacheService();
        store = mock(VectorStorePort.class);
        embedding = mock(EmbeddingService.class);
        cache.setVectorStore(store);
        cache.setEmbeddingService(embedding);
        when(embedding.embed(any())).thenReturn(new double[] {0.1, 0.2});
        when(embedding.embeddingFingerprint()).thenReturn("m|bge|1024");
    }

    @Test
    void findSqlReturnsAllThreeFields() {
        Map<String, Object> payload = new HashMap<String, Object>();
        payload.put("sql", "SELECT ...");
        payload.put("brief", "各年级班级数");
        payload.put("chartType", "bar");
        payload.put("embedTag", "m|bge|1024");
        payload.put("oid", 1L);
        payload.put("dsKey", "2");
        payload.put("modelId", "3");
        payload.put("ctxHash", "h");
        Document doc = Document.builder().id("x").metadata(payload).build();
        when(store.search(org.mockito.ArgumentMatchers.<VectorSearchRequest>any())).thenReturn(VectorSearchResult.of(
                Collections.singletonList(new ScoredDocument(doc, 0.99))));

        SqlVectorCacheService.SqlCacheRecord r =
                cache.findSql(1L, "2", "3", "h", "问题", 0.85, 300000L);
        assertNotNull(r);
        assertEquals("SELECT ...", r.sql);
        assertEquals("各年级班级数", r.brief);
        assertEquals("bar", r.chartType);
    }

    @Test
    void findSqlReturnsNullWhenNoSql() {
        Map<String, Object> payload = new HashMap<String, Object>();
        payload.put("brief", "只有标题没有 SQL");
        Document doc = Document.builder().id("x").metadata(payload).build();
        when(store.search(org.mockito.ArgumentMatchers.<VectorSearchRequest>any())).thenReturn(VectorSearchResult.of(
                Collections.singletonList(new ScoredDocument(doc, 0.99))));

        assertNull(cache.findSql(1L, "2", "3", "h", "问题", 0.85, 300000L));
    }

    @Test
    void legacyFindStillWorks() {
        Map<String, Object> payload = new HashMap<String, Object>();
        payload.put("sql", "SELECT 1");
        Document doc = Document.builder().id("x").metadata(payload).build();
        when(store.search(org.mockito.ArgumentMatchers.<VectorSearchRequest>any())).thenReturn(VectorSearchResult.of(
                Collections.singletonList(new ScoredDocument(doc, 0.99))));

        assertEquals("SELECT 1", cache.find(1L, "2", "3", "h", "问题", 0.85, 300000L));
    }
}
