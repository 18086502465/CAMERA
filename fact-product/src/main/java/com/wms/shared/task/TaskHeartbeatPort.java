package com.wms.shared.task;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 定时任务心跳端口（接口定义在 shared 共享内核，2026-12-10 P1-2）。
 *
 * <p><b>为什么需要</b>：现有 9 个 {@code @Scheduled} 任务没有任何"我还在跑"的记录。
 * 现场踩过「改模板不改现场 cron，磁盘巡检一直监控错分区」的坑 —— 任务静默停摆
 * 完全无感知。本端口让每个关键任务在入口 {@link #touch(String)} 写一行心跳，
 * 由独立巡检 {@code TaskStaleWatchTask} 扫描，超期未更新即报 {@code TASK_STALE}。
 *
 * <p><b>为什么放 shared</b>：touch 被 system / device / defect / analytics 四个域的任务调用，
 * 放任何一域的 infra 都会让其他域撞 ArchUnit 铁律①。与 {@code ExceptionEventPort}
 * 完全同构 —— 接口在 shared，实现在 shared/infra。
 *
 * <p><b>容错纪律</b>：{@link #touch(String)} 不允许抛异常 —— 心跳是旁路，
 * 写失败只记 WARN，绝不能让业务任务因为写心跳失败而中止。
 */
public interface TaskHeartbeatPort {

    /**
     * 记录一次任务执行（幂等 upsert：同一 taskKey 只更新 last_run_at）。
     *
     * @param taskKey 任务唯一键，约定用「域.任务」小写，如 {@code device.heartbeat-watch}
     */
    void touch(String taskKey);

    /**
     * 读取所有已登记任务的心跳时间。
     *
     * @return taskKey → lastRunAt（可能为 null，表示从未成功写入）
     */
    Map<String, LocalDateTime> loadAll();
}
