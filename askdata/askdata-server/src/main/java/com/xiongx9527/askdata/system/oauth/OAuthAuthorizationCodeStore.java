package com.xiongx9527.askdata.system.oauth;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

import java.io.Serializable;
import java.util.Map;
import java.util.UUID;

/**
 * OAuth 2.0 授权码存储（一次性消费）。
 *
 * <p>复用项目 {@link CacheManager}：memory 为进程内 Caffeine，redis 跨实例共享。
 * 授权码自带过期时间戳，除缓存 TTL 外再做精确校验。</p>
 *
 * <p>兑换时 {@link Cache#get} 后立即 {@link Cache#evict}：授权码只能用一次，
 * 第二次兑换返回 null（OAuth 2.0 authorization_code 单次语义）。</p>
 */
@Component
public class OAuthAuthorizationCodeStore {

    static final String CACHE_NAME = "askdata:oauth:code";

    private final CacheManager cacheManager;

    public OAuthAuthorizationCodeStore(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    /** 生成并保存授权码，返回随机码值。 */
    public String issue(String token, long userId, String clientId, String redirectUri, String scope, int ttlSeconds) {
        String code = UUID.randomUUID().toString().replace("-", "");
        Entry entry = new Entry(token, userId, clientId, redirectUri, scope,
                System.currentTimeMillis() + Math.max(1L, ttlSeconds) * 1000L);
        cache().put(code, entry);
        return code;
    }

    /**
     * 消费授权码：校验存在性、未过期、client_id 与 redirect_uri 逐字一致，通过后原子删除。
     *
     * @return 授权码条目；无效或已被兑换返回 null
     */
    public Entry consume(String code, String clientId, String redirectUri) {
        if (code == null || code.trim().isEmpty()) {
            return null;
        }
        Cache cache = cache();
        Cache.ValueWrapper wrapper = cache.get(code);
        if (wrapper == null || wrapper.get() == null) {
            return null;
        }
        // Redis/Jackson 后端会把 Entry 反序列化为 Map，内存后端仍是 Entry：两种都兼容。
        Entry entry = toEntry(wrapper.get());
        if (entry == null) {
            return null;
        }
        // 无论后续校验是否通过都先删除：授权码一次性，一旦进入兑换流程即作废，防重放。
        cache.evict(code);
        if (entry.expiredAt < System.currentTimeMillis()) {
            return null;
        }
        if (!equal(entry.clientId, clientId) || !equal(entry.redirectUri, redirectUri)) {
            return null;
        }
        return entry;
    }

    /** 缓存值 → Entry：兼容内存后端的 Entry 对象与 Redis/Jackson 后端的 Map。 */
    private static Entry toEntry(Object value) {
        if (value instanceof Entry) {
            return (Entry) value;
        }
        if (value instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) value;
            try {
                Entry e = new Entry(
                        str(m.get("token")),
                        lng(m.get("userId")),
                        str(m.get("clientId")),
                        str(m.get("redirectUri")),
                        str(m.get("scope")),
                        lng(m.get("expiredAt")));
                return e;
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static long lng(Object v) {
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return v == null ? 0L : Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private Cache cache() {
        Cache cache = cacheManager.getCache(CACHE_NAME);
        if (cache == null) {
            throw new IllegalStateException("OAuth 授权码缓存区域不可用：" + CACHE_NAME);
        }
        return cache;
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** 授权码承载的数据（可序列化，兼容 Redis JSON 后端）。 */
    public static class Entry implements Serializable {
        private static final long serialVersionUID = 1L;

        /** 签发时的 Sa-Token（直接作为 OAuth access_token 返回）。 */
        private String token;
        private long userId;
        private String clientId;
        private String redirectUri;
        private String scope;
        private long expiredAt;

        public Entry() { }

        Entry(String token, long userId, String clientId, String redirectUri, String scope, long expiredAt) {
            this.token = token;
            this.userId = userId;
            this.clientId = clientId;
            this.redirectUri = redirectUri;
            this.scope = scope;
            this.expiredAt = expiredAt;
        }

        public String getToken() { return token; }
        public long getUserId() { return userId; }
        public String getClientId() { return clientId; }
        public String getRedirectUri() { return redirectUri; }
        public String getScope() { return scope; }
        public long getExpiredAt() { return expiredAt; }
    }
}
