package com.xiongx9527.askdata.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiongx9527.askdata.chat.service.ChatModelClient;
import com.xiongx9527.askdata.chat.service.ChatModelRouter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** embedding 模型指纹：切模型后必须变化，否则查询向量缓存会误命中旧向量。 */
class EmbeddingFingerprintTest {

    private ChatModelRouter modelRouter;
    private EmbeddingService service;

    @BeforeEach
    void setUp() {
        modelRouter = mock(ChatModelRouter.class);
        service = new EmbeddingService(modelRouter, mock(ChatModelClient.class), new ObjectMapper());
    }

    private ChatModelRouter.ModelRef model(long id, String base, Integer dim) {
        return new ChatModelRouter.ModelRef(id, "m", base, "http://x", "k", "OPENAI", 0,
                Collections.emptyMap(), 0.7, dim);
    }

    @Test
    void fingerprintStableForSameModel() {
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(1L, "bge-m3:latest", 1024)));
        assertEquals(service.embeddingFingerprint(), service.embeddingFingerprint());
    }

    @Test
    void differentModelIdChangesFingerprint() {
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(1L, "bge-m3:latest", 1024)));
        String a = service.embeddingFingerprint();
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(2L, "bge-m3:latest", 1024)));
        assertNotEquals(a, service.embeddingFingerprint());
    }

    @Test
    void sameDimensionDifferentBaseModelChangesFingerprint() {
        // 关键场景：维度相同但语义空间不同（换另一个 1024 维模型），必须隔离
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(1L, "bge-m3:latest", 1024)));
        String a = service.embeddingFingerprint();
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(1L, "other-embed:latest", 1024)));
        assertNotEquals(a, service.embeddingFingerprint());
    }

    @Test
    void dimensionChangeChangesFingerprint() {
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(1L, "bge-m3:latest", 1024)));
        String a = service.embeddingFingerprint();
        when(modelRouter.embeddingModel()).thenReturn(Optional.of(model(1L, "bge-m3:latest", 768)));
        assertNotEquals(a, service.embeddingFingerprint());
    }

    @Test
    void noModelReturnsPlaceholder() {
        when(modelRouter.embeddingModel()).thenReturn(Optional.empty());
        assertEquals("none", service.embeddingFingerprint());
    }
}
