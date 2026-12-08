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

    private static List<DataStallWatchTask.Decision> evaluate(int now, int base, Set<String> offline) {
        Map<String, Integer> current = Collections.singletonMap("DA0000001", now);
        Map<String, Integer> baseline = Collections.singletonMap("DA0000001", base);
        return DataStallWatchTask.evaluate(current, baseline, offline, STALL, DROP, MIN_BASE);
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
