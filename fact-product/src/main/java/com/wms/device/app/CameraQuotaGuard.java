package com.wms.device.app;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 相机授权配额串行锁（JVM 级，2026-12-15 新增）。
 *
 * <p><b>为什么需要</b>：配额是「先查当前 REAL 台数、再写入新相机」两步。没有锁时，
 * 两个并发请求（双击保存 / 两个管理员同时新增 / 配置导入与手动新增并行）都可能读到
 * 同一个 N（&lt; 上限），随后都写入成功 → 实际建成 N+2 台，超出授权上限。
 * 本应用是单实例部署（systemd 托管一个 JVM），JVM 级锁即可覆盖；多实例部署时需改用
 * 数据库行锁或分布式锁。
 *
 * <p><b>为什么锁要持有到事务提交之后</b>：{@code @Transactional} 的提交发生在
 * Controller 方法返回之后。若在方法内 finally 就释放锁，下一个请求虽然拿到锁，
 * 却在 READ COMMITTED 下看不到上一个请求「已写入但未提交」的行 → 仍然超配。
 * 所以事务同步激活时把释放动作挂到 {@code afterCompletion}（提交/回滚之后）；
 * 无事务（单测 / 非事务调用）时在 finally 立即释放。
 *
 * <p>放在 {@code device.app} 而不是 Controller：ArchUnit 铁律④ 禁止 Controller 依赖
 * {@code java.util.concurrent} 与 {@code org.springframework.transaction.support}。
 */
public final class CameraQuotaGuard {

    private static final ReentrantLock LOCK = new ReentrantLock();

    private CameraQuotaGuard() {
    }

    /**
     * 在配额锁内执行「配额检查 + 写库」。
     *
     * @param action 临界区逻辑（必须在当前线程持有事务或自行提交）
     * @return action 的返回值
     */
    public static <T> T withLock(Supplier<T> action) {
        LOCK.lock();
        boolean deferredUnlock = false;
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        LOCK.unlock();
                    }
                });
                deferredUnlock = true;
            }
            return action.get();
        } finally {
            if (!deferredUnlock) {
                LOCK.unlock();
            }
        }
    }
}
