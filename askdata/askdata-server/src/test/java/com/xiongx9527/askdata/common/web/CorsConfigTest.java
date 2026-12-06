package com.xiongx9527.askdata.common.web;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CORS 配置单测（对齐 SQLBot {@code main.py} 的 CORSMiddleware + {@code init_dynamic_cors}）。
 */
class CorsConfigTest {

    @Test
    void parsesCommaAndSemicolonSeparatedOrigins() {
        List<String> origins = CorsConfig.parseOrigins("http://a.com, http://b.com;https://c.com/");
        assertEquals(Arrays.asList("http://a.com", "http://b.com", "https://c.com"), origins);
    }

    @Test
    void emptyOriginsFallBackToWildcard() {
        CorsConfig config = new CorsConfig("", null);
        assertEquals(Arrays.asList("*"), config.allOrigins());
    }

    @Test
    void nullOriginsFallBackToWildcard() {
        CorsConfig config = new CorsConfig(null, null);
        assertEquals(Arrays.asList("*"), config.allOrigins());
    }

    @Test
    void dynamicOriginsAreAddedAtRuntime() {
        CorsConfig config = new CorsConfig("http://a.com", null);
        config.addDynamicOrigins(Arrays.asList("https://assistant.example.com"));
        List<String> origins = config.allOrigins();
        assertTrue(origins.contains("http://a.com"));
        assertTrue(origins.contains("https://assistant.example.com"));
    }

    @Test
    void assistantDomainSupportsMultipleSeparators() {
        List<String> domains = CorsConfig.splitDomains("https://a.com, https://b.com;https://c.com/");
        assertEquals(Arrays.asList("https://a.com", "https://b.com", "https://c.com"), domains);
    }

    @Test
    void assistantDomainEmptyYieldsNoDomains() {
        assertTrue(CorsConfig.splitDomains(null).isEmpty());
        assertTrue(CorsConfig.splitDomains("").isEmpty());
        assertTrue(CorsConfig.splitDomains(" , ; ").isEmpty());
    }

    @Test
    void dynamicOriginsAreDeduplicatedAndWildcardStillPresent() {
        CorsConfig config = new CorsConfig("", null);
        config.addDynamicOrigins(Arrays.asList("https://a.com", "https://a.com/"));
        // 动态域名去重（只保留一个 https://a.com），且未配置 origins 时 '*' 始终兜底不被挤掉
        List<String> origins = config.allOrigins();
        assertEquals(2, origins.size(), origins.toString());
        assertTrue(origins.contains("*"), origins.toString());
        assertEquals(1, origins.stream().filter("https://a.com"::equals).count());
    }

    @Test
    void wildcardNeverCrowdedOutByDynamicOrigins() {
        // 回归：助手 domain 加入后不能把 '*' 挤掉，否则服务自身访问域名被 403
        CorsConfig config = new CorsConfig("", null);
        config.addDynamicOrigins(Arrays.asList("http://127.0.0.1:8082", "http://www.baidu.com"));
        assertTrue(config.allOrigins().contains("*"), config.allOrigins().toString());
    }
}
