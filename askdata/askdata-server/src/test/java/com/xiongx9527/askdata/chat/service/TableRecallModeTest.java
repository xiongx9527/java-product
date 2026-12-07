package com.xiongx9527.askdata.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiongx9527.askdata.datasource.repository.DatasourceRepository;
import com.xiongx9527.askdata.datasource.repository.FieldRepository;
import com.xiongx9527.askdata.datasource.repository.TableRepository;
import com.xiongx9527.askdata.datasource.embedding.TableEmbeddingService;
import com.xiongx9527.askdata.datasource.service.DatasourceService;
import com.xiongx9527.askdata.system.repository.SysArgRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 表召回模式（仿 Dify 经济型/质量型）单测：
 * - 经济型（默认）不调用 rerank，rankTables 传 topN；
 * - 质量型调用 rerank，rankTables 传 topK（> topN），并按 rerank 分数重排；
 * - rerank 不可用（返回 null）时退回粗召回，不丢候选。
 *
 * <p>通过反射调用私有 {@code topTableIds}，避免 buildSchemaText 的复杂依赖。</p>
 */
class TableRecallModeTest {

    private SchemaContextBuilder builder;
    private TableEmbeddingService tableEmbeddingService;
    private AskDataLlmPort askDataLlmPort;
    private SysArgRepository sysArgRepository;
    private Method topTableIds;

    @BeforeEach
    void setUp() throws Exception {
        tableEmbeddingService = mock(TableEmbeddingService.class);
        askDataLlmPort = mock(AskDataLlmPort.class);
        sysArgRepository = mock(SysArgRepository.class);
        builder = new SchemaContextBuilder(
                mock(DatasourceRepository.class), mock(TableRepository.class),
                mock(FieldRepository.class), mock(DatasourceService.class),
                null, null, mock(JdbcTemplate.class), new ObjectMapper(),
                tableEmbeddingService, null, null, sysArgRepository);
        builder.setAskDataLlmPort(askDataLlmPort);
        topTableIds = SchemaContextBuilder.class.getDeclaredMethod("topTableIds",
                long.class, String.class, String.class, List.class);
        topTableIds.setAccessible(true);
    }

    private void arg(String key, String value) {
        java.util.Map<String, Object> row = new java.util.HashMap<>();
        row.put("pval", value);
        when(sysArgRepository.findByPkey(key)).thenReturn(Optional.of(row));
    }

    @SuppressWarnings("unchecked")
    private List<Long> invoke(long dsId, String question, List<Long> orderedIds) throws Exception {
        return (List<Long>) topTableIds.invoke(builder, dsId, question, question, orderedIds);
    }

    @Test
    void economicalDefaultDoesNotRerank() throws Exception {
        List<Long> ordered = Arrays.asList(1L, 2L, 3L);
        when(tableEmbeddingService.rankTables(anyLong(), anyString(), anyString(), anyInt(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));

        List<Long> result = invoke(42L, "各年级班级数", ordered);

        assertEquals(ordered, result);
        verify(askDataLlmPort, never()).rerankScores(anyLong(), anyString(), org.mockito.ArgumentMatchers.anyList());
        // 默认 topN = 10（loadConfig().getTableCount()）
        verify(tableEmbeddingService).rankTables(eq(42L), eq("各年级班级数"), eq("各年级班级数"),
                eq(10), eq(0D), eq(0D));
    }

    @Test
    void highQualityUsesTopKAndRerank() throws Exception {
        arg("chat.table_recall_mode", "high_quality");
        arg("chat.table_recall_top_n", "2");
        arg("chat.table_recall_top_k", "4");
        List<Long> ordered = Arrays.asList(1L, 2L, 3L, 4L);
        when(tableEmbeddingService.rankTables(eq(42L), anyString(), anyString(), eq(4),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));
        when(tableEmbeddingService.tableDoc(anyLong())).thenAnswer(i -> "doc" + i.getArgument(0));
        when(askDataLlmPort.rerankScores(anyLong(), anyString(), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(Arrays.asList(0.1D, 0.9D, 0.3D, 0.5D));

        List<Long> result = invoke(42L, "各年级班级数", ordered);

        // 按分数降序取 topN=2：id2(0.9) > id4(0.5)
        assertEquals(Arrays.asList(2L, 4L), result);
        verify(askDataLlmPort).rerankScores(anyLong(), eq("各年级班级数"), org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void rerankUnavailableFallsBackToCoarseRecall() throws Exception {
        arg("chat.table_recall_mode", "high_quality");
        arg("chat.table_recall_top_n", "2");
        arg("chat.table_recall_top_k", "4");
        List<Long> ordered = Arrays.asList(1L, 2L, 3L, 4L);
        when(tableEmbeddingService.rankTables(anyLong(), anyString(), anyString(), anyInt(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));
        when(askDataLlmPort.rerankScores(anyLong(), anyString(), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(null);

        List<Long> result = invoke(42L, "各年级班级数", ordered);

        assertEquals(Arrays.asList(1L, 2L), result, "rerank 不可用时退回粗召回前 topN");
    }

    @Test
    void legacySemanticDisabledBecomesZeroWeight() throws Exception {
        arg("chat.table_recall_semantic", "false");
        List<Long> ordered = Arrays.asList(1L, 2L);
        when(tableEmbeddingService.rankTables(anyLong(), anyString(), anyString(), anyInt(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));

        invoke(42L, "各年级班级数", ordered);

        verify(tableEmbeddingService).rankTables(eq(42L), anyString(), anyString(), eq(10),
                eq(0D), eq(0D));
    }

    @Test
    void similarityThresholdPassedToRankTables() throws Exception {
        arg("chat.table_recall_mode", "high_quality");
        arg("chat.table_recall_similarity", "0.7");
        List<Long> ordered = Arrays.asList(1L, 2L);
        when(tableEmbeddingService.rankTables(anyLong(), anyString(), anyString(), anyInt(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));

        invoke(42L, "各年级班级数", ordered);

        verify(tableEmbeddingService).rankTables(eq(42L), anyString(), anyString(), eq(20),
                eq(0.7D), eq(0.7D));
    }

    @Test
    void semanticWeightOnePassedThrough() throws Exception {
        arg("chat.table_recall_mode", "high_quality");
        arg("chat.table_recall_semantic_weight", "1");
        List<Long> ordered = Arrays.asList(1L, 2L);
        when(tableEmbeddingService.rankTables(anyLong(), anyString(), anyString(), anyInt(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));

        invoke(42L, "各年级班级数", ordered);

        verify(tableEmbeddingService).rankTables(eq(42L), anyString(), anyString(), eq(20),
                eq(1D), eq(0.5D));
    }

    @Test
    void semanticWeightZeroPassedThrough() throws Exception {
        arg("chat.table_recall_mode", "high_quality");
        arg("chat.table_recall_semantic_weight", "0");
        List<Long> ordered = Arrays.asList(1L, 2L);
        when(tableEmbeddingService.rankTables(anyLong(), anyString(), anyString(), anyInt(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenReturn(new ArrayList<>(ordered));

        invoke(42L, "各年级班级数", ordered);

        verify(tableEmbeddingService).rankTables(eq(42L), anyString(), anyString(), eq(20),
                eq(0D), eq(0.5D));
    }
}
