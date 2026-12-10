package com.xiongx9527.askdata.common.util;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 在线问数请求的活跃标记，供后台批处理（如启动期向量回填）避让。
 *
 * <p>回填逐条 embed 前检查最近是否有在线请求，有则暂停——根治"回填独占 embedding 服务
 * 导致问数从 1.5s 涨到 5-40s"的问题，比固定启动延迟更可靠（用户随时可能发起请求）。</p>
 */
@Component
public class OnlineRequestTracker {

    private final AtomicLong lastOnlineAt = new AtomicLong(0L);

    /** 标记一次在线请求（问数入口调用）。 */
    public void mark() {
        lastOnlineAt.set(System.currentTimeMillis());
    }

    /** 最近 windowMs 内是否有在线请求。 */
    public boolean activeWithin(long windowMs) {
        return System.currentTimeMillis() - lastOnlineAt.get() < windowMs;
    }
}
