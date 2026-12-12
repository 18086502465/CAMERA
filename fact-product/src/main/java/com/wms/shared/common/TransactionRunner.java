package com.wms.shared.common;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 编程式事务执行器（2026-12-12 新增）。
 *
 * <p><b>为什么需要它</b>：有些场景声明式 {@code @Transactional} 表达不了 ——
 * 典型是「解析在事务外、只把落库阶段包进单事务」的两段式导入。
 * 这类逻辑过去直接在 Controller 里 {@code new TransactionTemplate(...)}，
 * 于是 Controller 依赖了 {@code org.springframework.transaction.support}，
 * 命中 ArchUnit 铁律④（规范 N1 §5.1）。</p>
 *
 * <p>把「怎么开事务」收进共享内核后，调用方只表达<b>意图</b>
 * （{@code txRunner.execute(() -> ...)}），不再接触事务基础设施类型。</p>
 *
 * <p><b>放在 shared 的理由</b>：它对七个业务域完全无感知，只包装
 * {@link PlatformTransactionManager} —— 符合铁律②「shared 零业务依赖」。</p>
 *
 * <p><b>与 {@code @Transactional} 的关系</b>：优先用注解。只有当「事务范围
 * 与 HTTP 请求范围不一致」或「需要按批/按段控制」时才用本类。
 * 规范 N1 §6 明确要求事务边界最终应在 app 层 —— 本类是过渡期的统一出口，
 * 不是把事务永久留在 Controller 的许可。</p>
 */
@Component
public class TransactionRunner {

    private final TransactionTemplate template;

    public TransactionRunner(PlatformTransactionManager transactionManager) {
        this.template = new TransactionTemplate(transactionManager);
    }

    /**
     * 在一个事务里执行动作，无返回值。
     *
     * <p>回滚语义与 {@code @Transactional} 默认值一致：动作抛出
     * {@link RuntimeException} 或 {@link Error} 时回滚。
     * 动作内部若要「单条失败不影响整体」，需自行 catch（如逐行导入的容错）。</p>
     */
    public void execute(Runnable action) {
        template.executeWithoutResult(status -> action.run());
    }

    /**
     * 在一个事务里执行并返回结果。
     */
    public <T> T executeAndReturn(java.util.function.Supplier<T> action) {
        return template.execute(status -> action.get());
    }
}
