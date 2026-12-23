package com.wms.analytics;

import com.wms.analytics.app.LineAnalyticsQueryService;
import com.wms.analytics.app.PreAggSummaryBuilder;
import com.wms.analytics.infra.repository.AnalyticsAggregationRepository;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository;
import com.wms.analytics.infra.repository.LineAnalyticsRepository;
import com.wms.analytics.infra.repository.PreAggSummaryRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-23 H-2：近 30 天日历历史段改走 30m 预聚合的契约测试。
 *
 * <p>锁定三件事：① 口径与明细 SQL 逐字段等价（可加量相加、cameraCount 跨段按 camera_id 去重）；
 * ② 覆盖不足 / 带筛选 / 异常时逐字回退原明细 SQL；③ 当日段只扫 1 天明细。</p>
 */
@ExtendWith(MockitoExtension.class)
class CalendarPreAggTest {

    @Mock private LineAnalyticsRepository lineAnalyticsRepository;
    @Mock private LineAnalyticsQueryRepository queryRepository;
    @Mock private AnalyticsAggregationRepository aggregationRepository;
    @Mock private PreAggSummaryBuilder preAggSummaryBuilder;
    @Mock private PreAggSummaryRepository preAggSummaryRepository;

    private static final LocalDateTime END = LocalDateTime.of(2026, 12, 23, 13, 30, 0);

    private LineAnalyticsQueryService service() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            com.wms.analytics.app.DailyAggregationService daily = new com.wms.analytics.app.DailyAggregationService(
                    aggregationRepository, executor,
                    org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));
            LineAnalyticsQueryService svc = new LineAnalyticsQueryService(lineAnalyticsRepository,
                    queryRepository, aggregationRepository, null, daily, true);
            ReflectionTestUtils.setField(svc, "tier2Enabled", true);
            ReflectionTestUtils.setField(svc, "preAggSummaryBuilder", preAggSummaryBuilder);
            ReflectionTestUtils.setField(svc, "preAggSummaryRepository", preAggSummaryRepository);
            return svc;
        } finally {
            executor.shutdownNow();
        }
    }

    private List<Map<String, Object>> call(LineAnalyticsQueryService svc, String defectType) {
        return ReflectionTestUtils.invokeMethod(svc, "resolveDailyCalendar", END,
                null, null, null, null, null, null,
                defectType, defectType, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> row(String day, Object camId, long images, long defects) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dayKey", day);
        m.put("cameraId", camId);
        m.put("imageCount", images);
        m.put("defectCount", defects);
        return m;
    }

    @Test
    @DisplayName("覆盖完整且无筛选：历史走 30m 预聚合 + 当日明细合并，相机跨段去重")
    void calendarMergesPreAggHistoryAndTodayDetail() {
        LocalDate histFirst = END.toLocalDate().minusDays(29);
        when(preAggSummaryBuilder.coversQuality30m(histFirst, END.toLocalDate().minusDays(1)))
                .thenReturn(true);
        when(preAggSummaryRepository.fetchCalendarByCamera(any(), any(), any(), any(), any(), any()))
                .thenReturn(Arrays.asList(
                        row("2026-12-22", 1L, 100, 40),
                        row("2026-12-22", 2L, 50, 10)));
        when(queryRepository.queryDefectImageDailyCalendarByCamera(anyString(), anyString(), any()))
                .thenReturn(Arrays.asList(
                        row("2026-12-23", 1L, 20, 5),   // 与历史同相机 1，跨段合并后 cameraCount 应为 2
                        row("2026-12-23", 3L, 7, 2)));

        List<Map<String, Object>> cal = call(service(), null);

        assertEquals(2, cal.size());
        assertEquals("2026-12-22", cal.get(0).get("dayKey"));
        assertEquals(150L, ((Number) cal.get(0).get("imageCount")).longValue());
        assertEquals(50L, ((Number) cal.get(0).get("defectCount")).longValue());
        assertEquals(2, ((Number) cal.get(0).get("cameraCount")).intValue());
        assertEquals("2026-12-23", cal.get(1).get("dayKey"));
        assertEquals(27L, ((Number) cal.get(1).get("imageCount")).longValue());
        assertEquals(7L, ((Number) cal.get(1).get("defectCount")).longValue());
        assertEquals(2, ((Number) cal.get(1).get("cameraCount")).intValue(),
                "相机 1 跨段重复只算 1 个，加相机 3 共 2 个");
        verify(queryRepository, never()).queryDefectImageDailyCalendar(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("30m 预聚合覆盖不足 → 回退原 30 天明细 SQL")
    void fallsBackWhenPreAggNotCovered() {
        when(preAggSummaryBuilder.coversQuality30m(any(), any())).thenReturn(false);
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("dayKey", "2026-12-23");
        when(queryRepository.queryDefectImageDailyCalendar(anyString(), anyString(), any()))
                .thenReturn(Collections.singletonList(legacy));

        List<Map<String, Object>> cal = call(service(), null);

        assertEquals(Collections.singletonList(legacy), cal);
        verify(preAggSummaryRepository, never()).fetchCalendarByCamera(any(), any(), any(), any(), any(), any());
        verify(queryRepository).queryDefectImageDailyCalendar(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("带缺陷类型筛选 → 预聚合无类型维度，回退原明细 SQL")
    void fallsBackWhenDefectTypeFiltered() {
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("dayKey", "2026-12-23");
        when(queryRepository.queryDefectImageDailyCalendar(anyString(), anyString(), any()))
                .thenReturn(Collections.singletonList(legacy));

        List<Map<String, Object>> cal = call(service(), "划痕");

        assertEquals(Collections.singletonList(legacy), cal);
        verify(preAggSummaryBuilder, never()).coversQuality30m(any(), any());
        verify(queryRepository).queryDefectImageDailyCalendar(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("预聚合取数异常 → 吞异常回退原明细 SQL，不影响主统计")
    void fallsBackOnPreAggException() {
        when(preAggSummaryBuilder.coversQuality30m(any(), any())).thenReturn(true);
        when(preAggSummaryRepository.fetchCalendarByCamera(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("db timeout"));
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("dayKey", "2026-12-23");
        when(queryRepository.queryDefectImageDailyCalendar(anyString(), anyString(), any()))
                .thenReturn(Collections.singletonList(legacy));

        List<Map<String, Object>> cal = call(service(), null);

        assertEquals(Collections.singletonList(legacy), cal);
        verify(queryRepository).queryDefectImageDailyCalendar(anyString(), anyString(), any());
    }
}
