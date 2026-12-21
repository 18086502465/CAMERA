package com.wms.analytics;

import com.wms.analytics.app.DailyAggregationService;
import com.wms.analytics.app.DefectImageSummaryFastAggregator;
import com.wms.analytics.app.LineAnalyticsQueryService;
import com.wms.analytics.infra.repository.AnalyticsAggregationRepository;
import com.wms.analytics.infra.repository.LineAnalyticsQueryRepository;
import com.wms.analytics.infra.repository.LineAnalyticsRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-16 第 1 层拆查询回归：fast 路径的 dailyCalendar 必须走独立按天聚合 SQL，
 * 且窗口固定为 end-29d 00:00 ~ end（与 SQL 路径、与既有契约测试口径一致）。
 *
 * <p>改造前 fast 路径从「近 30 天全量展平行」内存聚合日历，是 3.2s 冷查的主要放大器；
 * 改造后取数只覆盖主窗∪环比窗，日历由本测试锁定的 SQL 分支注入。</p>
 */
@ExtendWith(MockitoExtension.class)
class FastPathCalendarSqlTest {

    @Mock private LineAnalyticsRepository lineAnalyticsRepository;
    @Mock private LineAnalyticsQueryRepository queryRepository;
    @Mock private AnalyticsAggregationRepository aggregationRepository;
    @Mock private DefectImageSummaryFastAggregator aggregator;

    private LineAnalyticsQueryService fastService() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            DailyAggregationService daily = new DailyAggregationService(
                    aggregationRepository, executor,
                    org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));
            // 第 6 个参数 imageSummaryFastEnabled = true
            return new LineAnalyticsQueryService(lineAnalyticsRepository, queryRepository,
                    aggregationRepository, aggregator, daily, true);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("fast 路径：日历走 queryDefectImageDailyCalendar，窗口=end-29d~end，不 JOIN box")
    void fastCalendarUsesDailySqlWithRolling30DayWindow() {
        LocalDateTime end = LocalDateTime.of(2026, 12, 16, 15, 30, 0);
        LocalDateTime start = LocalDateTime.of(2026, 12, 16, 0, 0, 0);

        // aggregator 返回非空 data（kpi.totalCount>0 走 DEFECT_IMAGE 主分支）
        Map<String, Object> data = new LinkedHashMap<>();
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("totalCount", 5L);
        data.put("kpi", kpi);
        when(aggregator.build(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(data);
        when(queryRepository.queryOpenMappingExceptions()).thenReturn(new ArrayList<>());
        Map<String, Object> calRow = new LinkedHashMap<>();
        calRow.put("dayKey", "2026-12-16");
        when(queryRepository.queryDefectImageDailyCalendar(anyString(), anyString(), any()))
                .thenReturn(Collections.singletonList(calRow));

        LineAnalyticsQueryService svc = fastService();
        Map<String, Object> result = svc.buildSummary(start, end, null, null, null, null, null, null,
                null, null, null, null, null, null);

        // 断言 1：日历被 SQL 结果注入（不再是聚合器留的空列表）
        assertEquals(Collections.singletonList(calRow), result.get("dailyCalendar"));

        // 断言 2：调用的是按天聚合 SQL，且 joinCam 不含 defect_image_box
        ArgumentCaptor<String> join = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Object>> params = ArgumentCaptor.forClass(List.class);
        verify(queryRepository).queryDefectImageDailyCalendar(join.capture(), where.capture(), params.capture());
        assertTrue(join.getValue().contains("dim_camera"), "应 JOIN dim_camera，实际：" + join.getValue());
        assertTrue(!join.getValue().contains("defect_image_box"), "日历 join 不应含 box 表");
        assertTrue(where.getValue().contains("f.capture_time BETWEEN ? AND ?"));

        // 断言 3：窗口 = end-29d 的 00:00 ~ end
        Timestamp calStart = (Timestamp) params.getValue().get(0);
        Timestamp calEnd = (Timestamp) params.getValue().get(1);
        assertEquals(Timestamp.valueOf(end.toLocalDate().minusDays(29).atStartOfDay()), calStart);
        assertEquals(Timestamp.valueOf(end), calEnd);
    }
}
