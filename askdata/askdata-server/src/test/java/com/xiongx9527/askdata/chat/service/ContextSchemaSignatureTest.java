package com.xiongx9527.askdata.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiongx9527.askdata.datasource.embedding.DatasourceEmbeddingService;
import com.xiongx9527.askdata.datasource.embedding.TableEmbeddingService;
import com.xiongx9527.askdata.datasource.repository.DatasourceRepository;
import com.xiongx9527.askdata.datasource.repository.FieldRepository;
import com.xiongx9527.askdata.datasource.repository.TableRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 轻量上下文指纹的 schema 部分：验证所有影响 SQL 生成的表结构维度都能触发签名变化。 */
class ContextSchemaSignatureTest {

    private TableRepository tableRepository;
    private JdbcTemplate jdbc;
    private SchemaContextBuilder builder;

    @BeforeEach
    void setUp() {
        tableRepository = mock(TableRepository.class);
        jdbc = mock(JdbcTemplate.class);
        DatasourceRepository datasourceRepository = mock(DatasourceRepository.class);
        builder = new SchemaContextBuilder(datasourceRepository, tableRepository, mock(FieldRepository.class), null,
                mock(ChatModelClient.class), mock(ChatModelRouter.class), jdbc,
                new ObjectMapper(), mock(TableEmbeddingService.class),
                mock(DatasourceEmbeddingService.class), null);
    }

    private static Map<String, Object> table(long id, String name, String comment) {
        Map<String, Object> t = new HashMap<String, Object>();
        t.put("id", id);
        t.put("table_name", name);
        t.put("table_comment", comment);
        t.put("custom_comment", "");
        return t;
    }

    private static Map<String, Object> field(long id, long tableId, String name, String type, String comment) {
        Map<String, Object> f = new HashMap<String, Object>();
        f.put("id", id);
        f.put("table_id", tableId);
        f.put("field_name", name);
        f.put("field_type", type);
        f.put("field_comment", comment);
        f.put("custom_comment", "");
        f.put("checked", true);
        return f;
    }

    private void stub(List<Map<String, Object>> tables, List<Map<String, Object>> fields) {
        when(tableRepository.listByDsIdChecked(1L)).thenReturn(tables);
        when(jdbc.queryForList(anyString(), eq(1L))).thenReturn(fields);
    }

    @Test
    void sameSchemaProducesStableSignature() {
        stub(Collections.singletonList(table(1L, "grade", "年级表")),
                Collections.singletonList(field(10L, 1L, "grade_id", "bigint", "年级ID")));
        assertEquals(builder.contextSchemaSignature(1L), builder.contextSchemaSignature(1L));
    }

    @Test
    void tableCommentChangeInvalidatesSignature() {
        stub(Collections.singletonList(table(1L, "grade", "年级表")), Collections.emptyList());
        String before = builder.contextSchemaSignature(1L);
        stub(Collections.singletonList(table(1L, "grade", "年级信息表")), Collections.emptyList());
        assertNotEquals(before, builder.contextSchemaSignature(1L));
    }

    @Test
    void fieldCommentChangeInvalidatesSignature() {
        stub(Collections.singletonList(table(1L, "grade", "年级表")),
                Collections.singletonList(field(10L, 1L, "grade_id", "bigint", "年级ID")));
        String before = builder.contextSchemaSignature(1L);
        stub(Collections.singletonList(table(1L, "grade", "年级表")),
                Collections.singletonList(field(10L, 1L, "grade_id", "bigint", "主键")));
        assertNotEquals(before, builder.contextSchemaSignature(1L));
    }

    @Test
    void newFieldInvalidatesSignature() {
        stub(Collections.singletonList(table(1L, "grade", "年级表")),
                Collections.singletonList(field(10L, 1L, "grade_id", "bigint", "年级ID")));
        String before = builder.contextSchemaSignature(1L);
        stub(Collections.singletonList(table(1L, "grade", "年级表")),
                Arrays.asList(field(10L, 1L, "grade_id", "bigint", "年级ID"),
                        field(11L, 1L, "grade_name", "varchar", "年级名称")));
        assertNotEquals(before, builder.contextSchemaSignature(1L));
    }

    @Test
    void additionalTableInvalidatesSignature() {
        stub(Collections.singletonList(table(1L, "grade", "年级表")), Collections.emptyList());
        String before = builder.contextSchemaSignature(1L);
        stub(Arrays.asList(table(1L, "grade", "年级表"), table(2L, "class", "班级表")),
                Collections.singletonList(field(20L, 2L, "class_id", "bigint", "班级ID")));
        assertNotEquals(before, builder.contextSchemaSignature(1L));
    }
}
