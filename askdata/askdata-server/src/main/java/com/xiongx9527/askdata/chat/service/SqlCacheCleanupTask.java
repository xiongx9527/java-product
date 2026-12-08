package com.xiongx9527.askdata.chat.service;

import com.xiongx9527.askdata.system.repository.SysArgRepository;
import com.xiongx9527.askdata.common.util.Rows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * SQL 向量缓存过期清理定时任务。
 *
 * <p>Qdrant 向量无 TTL，本任务定期删除过期的按天桶（dayBucket）。
 * 保留天数来自参数配置页 {@code chat.sql_cache_retain_days}（默认 7 天），
 * 0 表示不清理（关闭）。执行间隔走 {@code askdata.sql-cache.cleanup-interval-ms}（默认 1 小时）。</p>
 */
@Component
public class SqlCacheCleanupTask {

    private static final Logger log = LoggerFactory.getLogger(SqlCacheCleanupTask.class);

    private static final String CLEANUP_LOCK_KEY = "askdata:sqlcache:cleanup";

    private final SqlVectorCacheService cacheService;
    private final SysArgRepository sysArgRepository;
    private final com.xiongx9527.askdata.common.lock.SingleWorkerGuard singleWorkerGuard;

    public SqlCacheCleanupTask(SqlVectorCacheService cacheService, SysArgRepository sysArgRepository,
                               @org.springframework.beans.factory.annotation.Autowired(required = false)
                               com.xiongx9527.askdata.common.lock.SingleWorkerGuard singleWorkerGuard) {
        this.cacheService = cacheService;
        this.sysArgRepository = sysArgRepository;
        this.singleWorkerGuard = singleWorkerGuard;
    }

    /** 保留天数：0 = 不清理。 */
    private int retainDays() {
        if (sysArgRepository == null) {
            return 7;
        }
        try {
            Optional<Map<String, Object>> row = sysArgRepository.findByPkey("chat.sql_cache_retain_days");
            if (!row.isPresent()) {
                return 7;
            }
            return Integer.parseInt(Rows.str(row.get(), "pval").trim());
        } catch (Exception e) {
            return 7;
        }
    }

    @Scheduled(fixedDelayString = "${askdata.sql-cache.cleanup-interval-ms:3600000}", initialDelay = 60000)
    public void cleanup() {
        int days = retainDays();
        if (days <= 0) {
            log.info("SQL 向量缓存清理已关闭（保留天数 = 0）");
            return;
        }
        boolean acquired = true;
        if (singleWorkerGuard != null) {
            try {
                acquired = singleWorkerGuard.tryAcquire(CLEANUP_LOCK_KEY);
            } catch (Exception e) {
                log.debug("sql cache cleanup guard unavailable, run locally: {}", e.getMessage());
            }
        }
        if (!acquired) {
            return;
        }
        try {
            cacheService.cleanupExpired(days);
        } catch (Exception e) {
            log.debug("sql cache scheduled cleanup error: {}", e.getMessage());
        } finally {
            if (singleWorkerGuard != null) {
                singleWorkerGuard.release(CLEANUP_LOCK_KEY);
            }
        }
    }
}
