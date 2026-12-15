package com.wms.device.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 相机配额串行锁测试（2026-12-15）。
 *
 * <p>冻结两条语义：①无事务时 action 结束（含抛异常）立即释放；②事务同步激活时
 * 锁必须持有到 afterCompletion（事务提交/回滚后）才释放，否则并发请求会在
 * 「已写入未提交」的窗口里读到旧台数导致超配。
 */
class CameraQuotaGuardTest {

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    /** 另起守护线程尝试抢锁：拿到返回 true；超时未拿到返回 false（线程泄漏也是守护线程，不阻塞 JVM 退出）。 */
    private static boolean canAcquireFromAnotherThread() throws InterruptedException {
        AtomicBoolean got = new AtomicBoolean(false);
        Thread t = new Thread(() -> CameraQuotaGuard.withLock(() -> {
            got.set(true);
            return null;
        }));
        t.setDaemon(true);
        t.start();
        t.join(500);
        return got.get();
    }

    @Test
    @DisplayName("无事务：normal 返回执行结果并立即释放锁")
    void releasesAfterNormalRun() throws Exception {
        assertEquals("ok", CameraQuotaGuard.withLock(() -> "ok"));
        assertTrue(canAcquireFromAnotherThread(), "action 结束后锁必须释放");
    }

    @Test
    @DisplayName("无事务：action 抛异常也要释放锁")
    void releasesOnException() throws Exception {
        try {
            CameraQuotaGuard.withLock(() -> {
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException expected) {
            // 预期异常原样抛出
        }
        assertTrue(canAcquireFromAnotherThread(), "异常路径不释放锁会导致后续所有相机写请求永久卡死");
    }

    @Test
    @DisplayName("事务激活：锁持有到 afterCompletion 之后才释放")
    void holdsUntilAfterCompletion() throws Exception {
        TransactionSynchronizationManager.initSynchronization();

        String result = CameraQuotaGuard.withLock(() -> {
            try {
                assertFalse(canAcquireFromAnotherThread(), "事务未提交前锁不应释放");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "held";
        });
        assertEquals("held", result);

        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        assertFalse(syncs.isEmpty(), "事务同步激活时应注册 afterCompletion 释放回调");
        syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        assertTrue(canAcquireFromAnotherThread(), "afterCompletion（含回滚）后锁必须释放");
    }
}
