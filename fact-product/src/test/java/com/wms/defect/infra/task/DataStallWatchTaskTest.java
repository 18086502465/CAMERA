package com.wms.defect.infra.task;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据断流 / 产量骤降判定测试（2026-12-08）。
 *
 * <p>锁住老板拍板的三件事：断流 10%、骤降 50%、基线样本不足 30 不判；
 * 以及「心跳已离线时不重复报断流」的依赖抑制。
 */
class DataStallWatchTaskTest {

    private static final double STALL = 0.10;
    private static final double DROP = 0.50;
    private static final int MIN_BASE = 30;

    @Test
    @DisplayName("低于基线 10% 报 DATA_STALL，并且不再重复报 OUTPUT_DROP")
    void stallWins() {
        List<DataStallWatchTask.Decision> d = evaluate(5, 100, Collections.emptySet());
        assertTrue(active(d, "DATA_STALL"));
        assertFalse(active(d, "OUTPUT_DROP"));
    }

    @Test
    @DisplayName("10%~50% 之间只报 OUTPUT_DROP")
    void outputDrop() {
        List<DataStallWatchTask.Decision> d = evaluate(30, 100, Collections.emptySet());
        assertFalse(active(d, "DATA_STALL"));
        assertTrue(active(d, "OUTPUT_DROP"));
    }

    @Test
    @DisplayName("达到基线 50% 以上不告警")
    void normalNoAlert() {
        List<DataStallWatchTask.Decision> d = evaluate(80, 100, Collections.emptySet());
        assertFalse(active(d, "DATA_STALL"));
        assertFalse(active(d, "OUTPUT_DROP"));
    }

    @Test
    @DisplayName("基线样本不足 30 不判（夜班本来就没产量，不能制造误报）")
    void smallBaselineNoAlert() {
        List<DataStallWatchTask.Decision> d = evaluate(0, 20, Collections.emptySet());
        assertFalse(active(d, "DATA_STALL"));
        assertFalse(active(d, "OUTPUT_DROP"));
    }

    @Test
    @DisplayName("相机已心跳离线时跳过断流告警（依赖抑制，避免一条故障刷两条）")
    void offlineSuppressesStall() {
        Set<String> offline = new HashSet<>();
        offline.add("DA0000001");
        List<DataStallWatchTask.Decision> d = evaluate(0, 100, offline);
        assertFalse(active(d, "DATA_STALL"));
        assertFalse(active(d, "OUTPUT_DROP"));
    }

    @Test
    @DisplayName("产量恢复后产出解除判定，且两台相机互不干扰")
    void recoveryAndIsolation() {
        Map<String, Integer> current = new HashMap<>();
        current.put("DA0000001", 100);
        current.put("DA0000002", 0);
        Map<String, Integer> baseline = new HashMap<>();
        baseline.put("DA0000001", 100);
        baseline.put("DA0000002", 100);
        List<DataStallWatchTask.Decision> d = DataStallWatchTask.evaluate(
                current, baseline, Collections.emptySet(), STALL, DROP, MIN_BASE);
        assertFalse(active(d, "DA0000001", "DATA_STALL"));
        assertTrue(active(d, "DA0000002", "DATA_STALL"));
        assertEquals(4, d.size());
    }

    @Test
    @DisplayName("突发上传的相机：窗口内只剩 1 张但仍在自身空档内，不报 HIGH 断流（2026-12-12）")
    void burstyCameraNotMarkedAsStall() {
        // DA5443647 现场实测：P50 40 秒、P99 2740 秒（45 分钟）。
        // 口径对齐窗口后，30 分钟窗口里只剩 1 张 → 1 < 22.5×10% 会误报 HIGH。
        // 距上次上传 30 分钟 < P99 45 分钟 → 属于它自己的正常间隙，只配 WARNING。
        Map<String, Integer> gap = new HashMap<>();
        gap.put("DA0000001", 1800);
        Map<String, Integer> p99 = new HashMap<>();
        p99.put("DA0000001", 2740);

        List<DataStallWatchTask.Decision> d = DataStallWatchTask.evaluate(
                Collections.singletonMap("DA0000001", 1),
                Collections.singletonMap("DA0000001", 100),
                Collections.emptySet(), STALL, DROP, MIN_BASE, 0.5, gap, p99);
        assertFalse(active(d, "DATA_STALL"), "在自身 P99 空档内不该报 HIGH");
        assertTrue(active(d, "OUTPUT_DROP"), "产量仍偏低，降级为 WARNING 提醒");
    }

    @Test
    @DisplayName("真的停了：距上次上传超出自身上传间隔 P99，HIGH 照报")
    void realSilenceStillRaisesStall() {
        Map<String, Integer> gap = new HashMap<>();
        gap.put("DA0000001", 7200);          // 2 小时没上传
        Map<String, Integer> p99 = new HashMap<>();
        p99.put("DA0000001", 2740);          // 它自己最多 45 分钟

        List<DataStallWatchTask.Decision> d = DataStallWatchTask.evaluate(
                Collections.singletonMap("DA0000001", 0),
                Collections.singletonMap("DA0000001", 100),
                Collections.emptySet(), STALL, DROP, MIN_BASE, 0.5, gap, p99);
        assertTrue(active(d, "DATA_STALL"));
    }

    private static List<DataStallWatchTask.Decision> evaluate(int now, int base, Set<String> offline) {
        Map<String, Integer> current = Collections.singletonMap("DA0000001", now);
        Map<String, Integer> baseline = Collections.singletonMap("DA0000001", base);
        return DataStallWatchTask.evaluate(current, baseline, offline, STALL, DROP, MIN_BASE);
    }

    @Test
    @DisplayName("基线按窗口对齐：30 分钟窗口不能拿每小时基线直接比（2026-12-12 修）")
    void baselineScaledByWindow() {
        // 相机每小时 100 张（稳态）。30 分钟窗口里只有 45 张——因为该看的基线是 50，不是 100。
        // 旧实现直接比 100 → 45 < 100×0.5 → 假 OUTPUT_DROP；
        // 现场 8 条未解除的 OUTPUT_DROP 里 DA9200623 / DA9200624 / DA6560422 就是这条口径错配。
        List<DataStallWatchTask.Decision> fixed = DataStallWatchTask.evaluate(
                Collections.singletonMap("DA0000001", 45),
                Collections.singletonMap("DA0000001", 100),
                Collections.emptySet(), STALL, DROP, MIN_BASE, 0.5);
        assertFalse(active(fixed, "DATA_STALL"));
        assertFalse(active(fixed, "OUTPUT_DROP"), "按 50 张基线，45 张是 90%，不该告警");

        // 同一组数据按旧口径（基线不缩放的 6 参重载）确实会报 —— 锁住"修的是什么"
        List<DataStallWatchTask.Decision> legacy = evaluate(45, 100, Collections.emptySet());
        assertTrue(active(legacy, "OUTPUT_DROP"));
    }

    @Test
    @DisplayName("窗口对齐后真实的断流仍能报出（不能把阈值一起放宽）")
    void realStallStillFiresAfterScaling() {
        // 每小时 100 张 → 30 分钟应有 50 张，实际 0 张：真断流
        List<DataStallWatchTask.Decision> d = DataStallWatchTask.evaluate(
                Collections.singletonMap("DA0000001", 0),
                Collections.singletonMap("DA0000001", 100),
                Collections.emptySet(), STALL, DROP, MIN_BASE, 0.5);
        assertTrue(active(d, "DATA_STALL"), "0 张远低于 50×10%=5，必须报断流");
    }

    private static boolean active(List<DataStallWatchTask.Decision> rows, String eventType) {
        return active(rows, "DA0000001", eventType);
    }

    private static boolean active(List<DataStallWatchTask.Decision> rows,
                                  String camera, String eventType) {
        for (DataStallWatchTask.Decision d : rows) {
            if (d.cameraCode.equals(camera) && d.eventType.equals(eventType)) {
                return d.active;
            }
        }
        return false;
    }
}
