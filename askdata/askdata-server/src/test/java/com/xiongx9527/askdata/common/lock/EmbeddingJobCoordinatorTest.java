package com.xiongx9527.askdata.common.lock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 向量任务协调器：启动回填与手动重建互斥。 */
class EmbeddingJobCoordinatorTest {

    private EmbeddingJobCoordinator coordinator;

    @BeforeEach
    void setUp() {
        coordinator = new EmbeddingJobCoordinator();
    }

    @Test
    void startupBackfillCanBeginWhenIdle() {
        assertTrue(coordinator.tryBeginStartupBackfill());
        assertTrue(coordinator.isTakeoverRequested() == false);
        coordinator.endStartupBackfill();
    }

    @Test
    void manualRebuildBlocksStartupBackfill() {
        coordinator.beginManualRebuild();
        assertFalse(coordinator.tryBeginStartupBackfill());
        coordinator.endManualRebuild();
        assertTrue(coordinator.tryBeginStartupBackfill());
        coordinator.endStartupBackfill();
    }

    @Test
    void takeoverRequestSetsFlagAndBackfillYields() {
        assertTrue(coordinator.tryBeginStartupBackfill());
        coordinator.requestTakeover();
        assertTrue(coordinator.isTakeoverRequested());
        // 启动回填让位
        coordinator.endStartupBackfill();
        assertFalse(coordinator.isTakeoverRequested());
    }

    @Test
    void doubleBeginStartupBackfillRejected() {
        assertTrue(coordinator.tryBeginStartupBackfill());
        assertFalse(coordinator.tryBeginStartupBackfill());
        coordinator.endStartupBackfill();
        assertTrue(coordinator.tryBeginStartupBackfill());
        coordinator.endStartupBackfill();
    }
}
