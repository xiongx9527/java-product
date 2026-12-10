package com.xiongx9527.askdata.common.lock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 向量回填任务的进程内协调器，避免「启动期后台回填」与「手动一键重建」并发双跑。
 *
 * <p>两者做同一批工作（术语/SQL 示例/表/数据源向量），并发既浪费 embedding 服务又互相干扰。
 * 协调规则：</p>
 * <ul>
 *   <li>启动回填开始前登记 active；若此时手动重建已在跑，则跳过；</li>
 *   <li>手动重建开始前请求接管（takeover），启动回填在步骤间隙轮询该标志并让位；</li>
 *   <li>手动重建等待启动回填让位（最多 5s）后再开始，结束后清标志。</li>
 * </ul>
 *
 * <p>用独立 Bean 而非在两侧互相注入，避免 EmbeddingIndexService ↔ EmbeddingBackfillRunner 循环依赖。</p>
 */
@Component
public class EmbeddingJobCoordinator {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingJobCoordinator.class);

    /** 启动期后台回填是否正在执行。 */
    private final AtomicBoolean startupBackfillActive = new AtomicBoolean(false);

    /** 手动重建请求接管：启动回填检测到后停止后续步骤。 */
    private final AtomicBoolean takeoverRequested = new AtomicBoolean(false);

    /** 手动重建是否正在执行。 */
    private final AtomicBoolean manualRebuildActive = new AtomicBoolean(false);

    /** 启动回填开始前登记；手动重建在跑或已有回填在跑则返回 false（跳过）。 */
    public boolean tryBeginStartupBackfill() {
        if (manualRebuildActive.get()) {
            return false;
        }
        if (!startupBackfillActive.compareAndSet(false, true)) {
            return false;
        }
        takeoverRequested.set(false);
        return true;
    }

    /** 启动回填结束登记。 */
    public void endStartupBackfill() {
        startupBackfillActive.set(false);
        takeoverRequested.set(false);
    }

    /** 启动回填是否应让位（步骤间隙 / 逐条循环轮询）。 */
    public boolean isTakeoverRequested() {
        return takeoverRequested.get();
    }

    /**
     * 手动重建请求接管，并等待启动回填让位（最多 15s）。
     *
     * <p>等待窗口需覆盖单次 embed 的最慢耗时（~5s，HTTP 调用不可中断）：回填在收到接管请求后
     * 会在当前 embed 结束、步骤间隙让位，15s 足以保证手动重建开始前回填已真正停止，避免并发。</p>
     */
    public void requestTakeover() {
        if (!startupBackfillActive.get()) {
            return;
        }
        takeoverRequested.set(true);
        log.info("手动重建请求接管，等待启动期回填让位...");
        for (int i = 0; i < 150 && startupBackfillActive.get(); i++) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (startupBackfillActive.get()) {
            log.warn("启动期回填未在 15s 内让位，手动重建继续（可能短暂并发）");
        } else {
            log.info("启动期回填已让位");
        }
    }

    /** 手动重建开始登记（在 requestTakeover 之后调用）。 */
    public void beginManualRebuild() {
        manualRebuildActive.set(true);
    }

    /** 手动重建结束登记。 */
    public void endManualRebuild() {
        manualRebuildActive.set(false);
        takeoverRequested.set(false);
    }
}
