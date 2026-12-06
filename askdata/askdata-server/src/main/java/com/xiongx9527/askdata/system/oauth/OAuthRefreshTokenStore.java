package com.xiongx9527.askdata.system.oauth;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

import java.io.Serializable;
import java.util.Map;
import java.util.UUID;

/**
 * OAuth 2.0 refresh_token 存储（轮换式）。
 *
 * <p>复用项目 {@link CacheManager}：memory 为进程内 Caffeine，redis 跨实例共享。
 * refresh_token 自带过期时间戳，除缓存 TTL 外再做精确校验。</p>
 *
 * <p>每次刷新通过 {@link #consume} 作废旧 token，再由调用方签发新 token（轮换，防重放），
 * 与 OAuth 2.0 最佳实践一致。</p>
 */
@Component
public class OAuthRefreshTokenStore {

    static final String CACHE_NAME = "askdata:oauth:refresh";

    private final CacheManager cacheManager;

    public OAuthRefreshTokenStore(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    /** 签发 refresh_token，返回随机串。 */
    public String issue(long userId, String clientId, String scope, int ttlSeconds) {
        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        Entry entry = new Entry(userId, clientId, scope,
                System.currentTimeMillis() + Math.max(1L, ttlSeconds) * 1000L);
        cache().put(token, entry);
        return token;
    }

    /**
     * 消费 refresh_token：校验存在性、未过期、client_id 逐字一致，通过后删除（轮换）。
     *
     * @return refresh_token 条目；无效或已使用返回 null
     */
    public Entry consume(String token, String clientId) {
        if (token == null || token.trim().isEmpty()) {
            return null;
        }
        Cache cache = cache();
        Cache.ValueWrapper wrapper = cache.get(token);
        if (wrapper == null || wrapper.get() == null) {
            return null;
        }
        Entry entry = toEntry(wrapper.get());
        if (entry == null) {
            return null;
        }
        // 一旦进入刷新流程即作废（轮换），无论后续校验是否通过
        cache.evict(token);
        if (entry.expiredAt < System.currentTimeMillis()) {
            return null;
        }
        if (!equal(entry.clientId, clientId)) {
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
                return new Entry(lng(m.get("userId")), str(m.get("clientId")),
                        str(m.get("scope")), lng(m.get("expiredAt")));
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
            throw new IllegalStateException("OAuth refresh_token 缓存区域不可用：" + CACHE_NAME);
        }
        return cache;
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** refresh_token 承载的数据（可序列化，兼容 Redis JSON 后端）。 */
    public static class Entry implements Serializable {
        private static final long serialVersionUID = 1L;

        private long userId;
        private String clientId;
        private String scope;
        private long expiredAt;

        public Entry() { }

        Entry(long userId, String clientId, String scope, long expiredAt) {
            this.userId = userId;
            this.clientId = clientId;
            this.scope = scope;
            this.expiredAt = expiredAt;
        }

        public long getUserId() { return userId; }
        public String getClientId() { return clientId; }
        public String getScope() { return scope; }
        public long getExpiredAt() { return expiredAt; }
    }
}
