package com.wms.defect.infra.task;

import com.wms.defect.infra.repository.UploadLogRepository;
import com.wms.shared.exception.ExceptionCategory;
import com.wms.shared.exception.ExceptionEventPort;
import com.wms.shared.exception.ExceptionSeverity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link UploadFailureRateTask} 契约测试（2026-12-08）。
 *
 * <p>锁住四件「改错了会让监控失效」的事：
 * <ol>
 *   <li><b>小样本不告警</b> —— 窗口里只有 3 张图失败 1 张就是 33%，天天误报会把真实问题淹没；</li>
 *   <li><b>成功也要记流水</b> —— 失败率的分母是「尝试数」，只记失败会让失败率恒为 100%；</li>
 *   <li><b>回落后自动解除</b> —— 否则产生「永远不 resolve 的僵尸告警」（旧表 DISK_USAGE_HIGH
 *       就因为只有告警没有解除挂了半个月）；</li>
 *   <li><b>高失败率升级为 CRITICAL</b> —— 超过 3 倍阈值意味着大面积丢图，不能和普通高危同级。</li>
 * </ol>
 *
 * <p>用测试替身而非 Spring 容器：本任务无事务、无 DB 之外依赖，
 * 起容器只为跑三个分支不划算。
 */
class UploadFailureRateTaskTest {

    /** 记录上报调用的端口替身。 */
    private static class RecordingPort implements ExceptionEventPort {
        final List<Map<String, Object>> reported = new ArrayList<>();
        final AtomicInteger markRecoveredCalls = new AtomicInteger();
        int lastRecoveredCount = 0;

        @Override
        public Long report(ExceptionCategory category, String eventType, ExceptionSeverity severity,
                           String sourceKey, String title, String message, Map<String, Object> detail,
                           String suggestedAction, String cameraCode, String refPath) {
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("category", category);
            call.put("eventType", eventType);
            call.put("severity", severity);
            call.put("sourceKey", sourceKey);
            call.put("title", title);
            call.put("message", message);
            call.put("detail", detail);
            reported.add(call);
            return (long) reported.size();
        }

        @Override
        public int markRecovered(String sourceKey, String eventType) {
            markRecoveredCalls.incrementAndGet();
            return lastRecoveredCount;
        }

        @Override
        public boolean resolve(Long eventId, String by, String comment) {
            return false;
        }
    }

    /** 返回预设统计的仓储替身。 */
    private static class StubRepository extends UploadLogRepository {
        long total;
        long failed;
        List<Map<String, Object>> cameras = new ArrayList<>();
        Map<String, Object> totals = new LinkedHashMap<>();

        @Override
        public Map<String, Object> windowTotals(int windowMinutes) {
            totals.put("total", total);
            totals.put("failed", failed);
            totals.put("success", total - failed);
            return totals;
        }

        @Override
        public List<Map<String, Object>> windowStatsByCamera(int windowMinutes) {
            return cameras;
        }
    }

    private UploadFailureRateTask task;
    private RecordingPort port;
    private StubRepository repo;

    @BeforeEach
    void setUp() {
        task = new UploadFailureRateTask();
        port = new RecordingPort();
        repo = new StubRepository();
        ReflectionTestUtils.setField(task, "uploadLogRepository", repo);
        ReflectionTestUtils.setField(task, "exceptionEventPort", port);
        ReflectionTestUtils.setField(task, "windowMinutes", 60);
        ReflectionTestUtils.setField(task, "thresholdPercent", 5.0);
        ReflectionTestUtils.setField(task, "minSamples", 20);
    }

    @Test
    @DisplayName("小样本不告警：3 张失败 1 张（33%）也不报")
    void smallSampleDoesNotAlert() {
        repo.total = 3;
        repo.failed = 1;

        task.checkFailureRate();

        assertTrue(port.reported.isEmpty(), "样本不足却产生了告警");
        // ★ 也不解除：避免「夜里没生产→解除→早上开工又告警」来回抖动
        assertEquals(0, port.markRecoveredCalls.get(), "样本不足时不应自动解除");
    }

    @Test
    @DisplayName("样本恰好等于下限且失败率超阈值 → 告警")
    void exactMinSamplesAlerts() {
        repo.total = 20;
        repo.failed = 2;   // 10% > 5%

        task.checkFailureRate();

        assertEquals(1, port.reported.size());
        assertEquals("UPLOAD_FAILURE_RATE", port.reported.get(0).get("eventType"));
        assertEquals(ExceptionCategory.IMAGE, port.reported.get(0).get("category"));
    }

    @Test
    @DisplayName("失败率低于阈值 → 不告警且自动解除已有事件")
    void belowThresholdAutoResolves() {
        repo.total = 1000;
        repo.failed = 3;   // 0.3%，现场正常水平
        port.lastRecoveredCount = 1;

        task.checkFailureRate();

        assertTrue(port.reported.isEmpty(), "正常失败率不应告警");
        assertEquals(1, port.markRecoveredCalls.get(), "水位回落必须自动解除，否则产生僵尸告警");
    }

    @Test
    @DisplayName("失败率超阈值但未达 3 倍 → HIGH")
    void moderateRateIsHigh() {
        repo.total = 100;
        repo.failed = 10;   // 10% ≥ 5% 但 < 15%

        task.checkFailureRate();

        assertEquals(ExceptionSeverity.HIGH, port.reported.get(0).get("severity"));
    }

    @Test
    @DisplayName("失败率超 3 倍阈值 → CRITICAL（正在大面积丢图）")
    void severeRateIsCritical() {
        repo.total = 100;
        repo.failed = 20;   // 20% ≥ 15%（3 倍阈值）

        task.checkFailureRate();

        assertEquals(ExceptionSeverity.CRITICAL, port.reported.get(0).get("severity"));
    }

    @Test
    @DisplayName("告警 detail 带窗口/总数/失败数/失败率 —— 现场要的是可判断的数，不是「有问题」")
    void detailCarriesActionableNumbers() {
        repo.total = 200;
        repo.failed = 40;   // 20%

        task.checkFailureRate();

        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) port.reported.get(0).get("detail");
        assertNotNull(detail);
        assertEquals(60, detail.get("windowMinutes"));
        assertEquals(200L, detail.get("total"));
        assertEquals(40L, detail.get("failed"));
        assertEquals(20.0, detail.get("failureRate"));
        assertEquals(5.0, detail.get("thresholdPercent"));
    }

    @Test
    @DisplayName("detail 带失败最多的相机 —— 现场要的是「哪台相机有问题」")
    void detailCarriesTopCameras() {
        repo.total = 200;
        repo.failed = 40;
        Map<String, Object> cam = new LinkedHashMap<>();
        cam.put("cameraId", "DA9200621");
        cam.put("total", 50L);
        cam.put("failed", 30L);
        repo.cameras = new ArrayList<>(Arrays.asList(cam));

        task.checkFailureRate();

        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) port.reported.get(0).get("detail");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top = (List<Map<String, Object>>) detail.get("topCameras");
        assertNotNull(top);
        assertEquals(1, top.size());
        assertEquals("DA9200621", top.get(0).get("cameraId"));
        assertEquals(60.0, top.get(0).get("failureRate"));
        // 正文里也要点名，否则现场只看列表标题不知道该查哪台
        String message = String.valueOf(port.reported.get(0).get("message"));
        assertTrue(message.contains("DA9200621"), "告警正文未点名失败最多的相机: " + message);
    }

    @Test
    @DisplayName("失败数为 0 的相机不进 topCameras（只列真有失败的）")
    void zeroFailureCamerasExcluded() {
        repo.total = 200;
        repo.failed = 40;
        Map<String, Object> clean = new LinkedHashMap<>();
        clean.put("cameraId", "CLEAN-CAM");
        clean.put("total", 100L);
        clean.put("failed", 0L);
        repo.cameras = new ArrayList<>(Arrays.asList(clean));

        task.checkFailureRate();

        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) port.reported.get(0).get("detail");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top = (List<Map<String, Object>>) detail.get("topCameras");
        assertTrue(top.isEmpty(), "0 失败的相机不应出现在失败榜里");
    }

    @Test
    @DisplayName("端口未装配时静默跳过（巡检不能因缺 Bean 而抛异常）")
    void nullPortIsTolerated() {
        ReflectionTestUtils.setField(task, "exceptionEventPort", null);
        repo.total = 100;
        repo.failed = 50;

        // 不抛异常即通过
        task.checkFailureRate();
    }

    @Test
    @DisplayName("仓储抛异常时任务不崩（巡检自身故障不能连累其他任务）")
    void repositoryFailureDoesNotCrash() {
        ReflectionTestUtils.setField(task, "uploadLogRepository", new UploadLogRepository() {
            @Override
            public Map<String, Object> windowTotals(int windowMinutes) {
                throw new IllegalStateException("模拟 DB 不可用");
            }
        });

        // 不抛异常即通过
        task.checkFailureRate();
        assertTrue(port.reported.isEmpty());
    }

    @Test
    @DisplayName("窗口配置非法（0/负数）时兜底为 60 分钟，不能算出 0 窗口")
    void invalidWindowFallsBackToSixty() {
        ReflectionTestUtils.setField(task, "windowMinutes", 0);
        repo.total = 100;
        repo.failed = 20;

        task.checkFailureRate();

        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) port.reported.get(0).get("detail");
        assertEquals(60, detail.get("windowMinutes"), "非法窗口必须兜底，不能传 0 给 SQL");
    }

    @Test
    @DisplayName("去重键固定为 upload:global —— 同类问题合并成一条，不刷屏")
    void sourceKeyIsGlobal() {
        repo.total = 100;
        repo.failed = 20;

        task.checkFailureRate();

        assertEquals("upload:global", port.reported.get(0).get("sourceKey"));
    }

    @Test
    @DisplayName("端口 markRecovered 返回 0 时不产生「已解除」误报")
    void recoveredCountZeroIsHandled() {
        repo.total = 1000;
        repo.failed = 1;
        port.lastRecoveredCount = 0;

        task.checkFailureRate();

        assertEquals(1, port.markRecoveredCalls.get());
        assertTrue(port.reported.isEmpty());
        assertFalse(port.reported.size() > 0);
    }
}
