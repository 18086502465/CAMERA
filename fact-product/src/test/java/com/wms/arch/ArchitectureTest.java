package com.wms.arch;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DDD 架构守护（方案 C6 已确认）：固化六域依赖铁律，防止重构成果回退。
 *
 * <p>四条铁律（前三条与《重构方案-后端DDD拆分-20261104.md》一致，铁律④于 2026-12-12 新增）：</p>
 * <ol>
 *   <li><b>跨域只走 app 接口</b> —— 业务域类不得依赖其他域的 {@code infra} 层
 *       （Repository/Mapper 是各域私有实现）。存量 13 处已冻结在 FROZEN_CROSS_DOMAIN，
 *       <b>只允许清零、不允许新增</b>：任何新违规直接测试失败。</li>
 *   <li><b>shared 零业务依赖</b> —— 共享内核不得反向依赖任何业务域。</li>
 *   <li><b>domain/model 纯净</b> —— 实体层不得依赖 api/app/infra 层。</li>
 *   <li><b>Controller 不持有基础设施</b> —— 不得依赖调度（scheduling）、并发（concurrent）、
 *       编程式事务（transaction.support）。这三类都属 {@code infra/task} 或 {@code app} 层，
 *       出现在 Controller 里意味着业务逻辑泡在 HTTP 入口、无法脱离容器测试。
 *       存量为 <b>0</b>（2026-12-12 清零；{@code FROZEN_CONTROLLER_INFRA} 保留为空集合，
 *       <b>新增一处即失败</b>）。规范见 {@code docs/规范-后端分层职责.md} §5.1。</li>
 * </ol>
 *
 * <p><b>没有裸 Map 冻结集</b>：{@code ResultVO<Map<String,Object>>} 出口的数量（2026-12-14 实测 99 处）
 * 不在本类守护范围内，见 {@code docs/规范-响应契约.md} §5（该文已更正"曾称冻结在 ArchitectureTest"的说法）。</p>
 *
 * <p>设计上的合法例外（不在任何规则约束内）：</p>
 * <ul>
 *   <li>{@code com.wms.init.SchemaInitializer} —— P5 统一启动期建表入口，
 *       需要跨域调度各域 Repository；</li>
 *   <li>{@code com.wms.TimeBucketApplication} —— 装配根，@MapperScan 需要列举各域。</li>
 * </ul>
 */
@AnalyzeClasses(packages = "com.wms", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final List<String> DOMAINS = Arrays.asList(
            "iam", "masterdata", "device", "defect", "inspection", "analytics", "system");

    /**
     * 跨域 infra 存量违规冻结清单（P6 后续任务：接口化清零后逐项移除）。
     * 格式 = "违规类全名 -> 被依赖类全名"。
     */
    private static final Set<String> FROZEN_CROSS_DOMAIN = new HashSet<>(Arrays.asList(
            "com.wms.defect.app.DefectImageServiceImpl -> com.wms.device.infra.mapper.CameraImageMapper",
            "com.wms.defect.app.DefectImageServiceImpl -> com.wms.device.infra.mapper.CameraStatusMapper",
            "com.wms.analytics.api.CameraDashboardController -> com.wms.device.infra.mapper.CameraStatusMapper",
            "com.wms.system.api.ConfigImportController -> com.wms.device.infra.mapper.CameraStatusMapper",
            "com.wms.system.api.ConfigImportController -> com.wms.masterdata.infra.mapper.DimFactoryMapper",
            "com.wms.system.api.ConfigImportController -> com.wms.masterdata.infra.mapper.DimProductionLineMapper",
            "com.wms.system.api.ConfigImportController -> com.wms.masterdata.infra.mapper.DimWorkstationMapper",
            "com.wms.system.infra.task.DataCleanupTask -> com.wms.analytics.infra.mapper.FactProduction30minMapper",
            "com.wms.system.infra.task.DataCleanupTask -> com.wms.analytics.infra.mapper.FactProduction30minArchiveMapper",
            "com.wms.system.infra.task.DataCleanupTask -> com.wms.device.infra.mapper.CameraImageMapper",
            "com.wms.system.infra.task.DataCleanupTask -> com.wms.device.infra.mapper.CameraStatusMapper",
            "com.wms.system.infra.task.DataCleanupTask -> com.wms.iam.infra.mapper.SysOperationLogMapper",
            "com.wms.system.infra.task.InitTimeBucketRunner -> com.wms.analytics.infra.mapper.DimTimeBucket30minMapper"));

    /**
     * 铁律④ 存量违规冻结清单（2026-12-12 实测，规范见 docs/规范-后端分层职责.md §5.1）。
     *
     * <p><b>当前已全部清零（集合为空）</b>，规则对全部 Controller 生效：</p>
     * <ul>
     *   <li><b>LineAnalyticsController</b> —— 3 个 {@code @Scheduled}
     *       （2 个日聚合 + 1 个以全限定名书写的缓存预热）、{@code TransactionTemplate}、
     *       {@code ExecutorService}/{@code Executors} 均已迁至
     *       {@code app/DailyAggregationService} + {@code infra/task/*Task}</li>
     *   <li><b>DailyReportController</b> —— 2 个 {@code @Scheduled}（以全限定名书写）
     *       迁至 {@code infra/task/DailyReportWarmupTask}，预热实现经
     *       {@code app/DailyReportWarmupPort} 暴露</li>
     *   <li><b>ConfigImportController</b> —— {@code TransactionTemplate} 改由
     *       {@code shared/common/TransactionRunner} 承担</li>
     * </ul>
     *
     * <p><b>保留空集合而非删除常量</b>：新增违规应立即失败，不需要「先加冻结点再改」的
     * 逃生通道；集合留空也让 {@code frozenControllerInfraEntriesMustStillViolate}
     * 继续有效（一旦有人往清单里补条目，自检会验证它是否真的违规）。</p>
     */
    private static final Set<String> FROZEN_CONTROLLER_INFRA = new HashSet<>();

    /** 铁律④ 界定为「基础设施」的三个包前缀 */
    private static final List<String> INFRA_PACKAGE_PREFIXES = Arrays.asList(
            "org.springframework.scheduling",
            "java.util.concurrent",
            "org.springframework.transaction.support");

    private static String domainOf(String packageName) {
        for (String d : DOMAINS) {
            if (packageName.equals("com.wms." + d) || packageName.startsWith("com.wms." + d + ".")) {
                return d;
            }
        }
        return null;
    }

    /** 铁律①：跨域不得依赖他人 infra（冻结存量，只许清零不许新增） */
    @ArchTest
    static void crossDomainMustNotDependOnOtherDomainInfra(JavaClasses classes) {
        List<String> violations = new ArrayList<>();
        for (JavaClass clazz : classes) {
            String fromDom = domainOf(clazz.getPackageName());
            if (fromDom == null) {
                continue;   // init / 装配根等设计例外
            }
            clazz.getDirectDependenciesFromSelf().forEach(dep -> {
                JavaClass target = dep.getTargetClass();
                String toDom = domainOf(target.getPackageName());
                if (toDom != null && !toDom.equals(fromDom)
                        && target.getPackageName().contains(".infra.")) {
                    String key = clazz.getName() + " -> " + target.getName();
                    if (!FROZEN_CROSS_DOMAIN.contains(key)) {
                        violations.add(key + "（位置: " + dep.getDescription() + "）");
                    }
                }
            });
        }
        assertTrue(violations.isEmpty(),
                "发现新增的跨域 infra 依赖（铁律①：跨域只走 app 接口，禁止新增）:\n  "
                        + String.join("\n  ", violations));
    }

    /** 铁律②：shared 共享内核零业务域依赖 */
    @ArchTest
    static final ArchRule sharedMustNotDependOnDomains =
            ArchRuleDefinition.noClasses()
                    .that().resideInAPackage("com.wms.shared..")
                    .should().dependOnClassesThat(new DescribedPredicate<JavaClass>(" reside in a business domain") {
                        @Override
                        public boolean test(JavaClass input) {
                            return domainOf(input.getPackageName()) != null;
                        }
                    })
                    .because("共享内核是所有域的底座，反向依赖会造成循环（铁律②）");

    /** 铁律③：domain/model 实体层纯净，不依赖 api/app/infra */
    @ArchTest
    static final ArchRule domainModelMustStayPure =
            ArchRuleDefinition.noClasses()
                    .that().resideInAPackage("..domain.model..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..api..", "..app..", "..infra..")
                    .because("实体是领域的被动模型，依赖实现层会造成反向耦合（铁律③）");

    /**
     * 铁律④：Controller 不得持有调度 / 并发 / 编程式事务基础设施。
     *
     * <p>这三类依赖出现在 Controller 里是「分层失效」的确定信号：
     * 定时任务该在 {@code infra/task}，线程池该由配置类统一建 Bean，
     * 事务边界该在 {@code app} 层。留在 Controller 的后果是业务逻辑无法脱离
     * Spring 容器测试 —— 这正是 analytics 域 4 个 Controller 零测试的根因。</p>
     *
     * <p>用 {@code getDirectDependenciesFromSelf()} 而非 ArchRule 的包匹配，
     * 是为了能抓到以全限定名书写的注解（{@code DailyReportController} 就是
     * {@code @org.springframework.scheduling.annotation.Scheduled}，
     * 按 {@code ^import} 做文本检索会漏）。</p>
     */
    @ArchTest
    static void controllerMustNotOwnInfrastructure(JavaClasses classes) {
        List<String> violations = new ArrayList<>();
        for (JavaClass clazz : classes) {
            if (!clazz.getSimpleName().endsWith("Controller")) {
                continue;
            }
            if (FROZEN_CONTROLLER_INFRA.contains(clazz.getName())) {
                continue;
            }
            clazz.getDirectDependenciesFromSelf().forEach(dep -> {
                String targetPkg = dep.getTargetClass().getPackageName();
                for (String prefix : INFRA_PACKAGE_PREFIXES) {
                    if (targetPkg.startsWith(prefix)) {
                        violations.add(clazz.getName() + " -> " + dep.getTargetClass().getName()
                                + "（位置: " + dep.getDescription() + "）");
                        break;
                    }
                }
            });
        }
        assertTrue(violations.isEmpty(),
                "发现 Controller 新增的调度/并发/事务依赖（铁律④：这些属 infra/task 或 app 层，"
                        + "见 docs/规范-后端分层职责.md §5.1）:\n  "
                        + String.join("\n  ", violations));
    }

    /**
     * 铁律④ 的自检：冻结清单里的类必须仍然存在且仍然违规。
     *
     * <p>作用是把「清理完忘记删冻结项」变成测试失败。若某个类已改造干净，
     * 它不该再出现在冻结清单里 —— 本测试会失败并提示删除。反过来，若类被改名
     * 或删除，也会失败，避免清单里挂着幽灵条目。</p>
     */
    @ArchTest
    static void frozenControllerInfraEntriesMustStillViolate(JavaClasses classes) {
        List<String> stale = new ArrayList<>();
        for (String frozen : FROZEN_CONTROLLER_INFRA) {
            JavaClass clazz = classes.get(frozen);
            if (clazz == null) {
                stale.add(frozen + "（类已不存在，请从 FROZEN_CONTROLLER_INFRA 删除）");
                continue;
            }
            boolean stillViolates = clazz.getDirectDependenciesFromSelf().stream()
                    .anyMatch(dep -> {
                        String pkg = dep.getTargetClass().getPackageName();
                        return INFRA_PACKAGE_PREFIXES.stream().anyMatch(pkg::startsWith);
                    });
            if (!stillViolates) {
                stale.add(frozen + "（已改造干净，请从 FROZEN_CONTROLLER_INFRA 删除）");
            }
        }
        assertTrue(stale.isEmpty(),
                "冻结清单与代码实际状态不一致（清单只许清零，不许挂幽灵条目）:\n  "
                        + String.join("\n  ", stale));
    }
}
