package com.wms.defect;

import com.wms.defect.app.DefectImageServiceImpl;
import com.wms.defect.infra.repository.DefectImageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * camera-summaries 短缓存测试（2026-12-10 性能优化）。
 *
 * <p>冻结行为：同参数重复调用只回源一次（60s 缓存命中）；不同参数各自回源（键隔离）；
 * refresh=true 时跳过缓存强制回源（页面刷新按钮）。
 * 这条测试锁住「相机状态页 30s 轮询不会每次都打 4.4s 全量查询」这一优化，
 * 防止以后有人误删缓存导致性能回退。
 */
class DefectImageSummariesCacheTest {

    private DefectImageServiceImpl service;
    private DefectImageRepository repository;

    @BeforeEach
    void setUp() {
        service = new DefectImageServiceImpl();
        repository = mock(DefectImageRepository.class);
        ReflectionTestUtils.setField(service, "defectImageRepository", repository);
        // schemaChecked=true + 更新时间戳，让 ensureSchema() 走缓存分支不触发真实 DDL
        ReflectionTestUtils.setField(service, "schemaChecked", true);
        ReflectionTestUtils.setField(service, "lastSchemaCheckAt", System.currentTimeMillis());

        List<Map<String, Object>> fake = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cameraId", "CAM1");
        row.put("imageCount", 3L);
        fake.add(row);
        when(repository.listCameraSummaries(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(fake);
        // 批量最近图查询返回空，不影响本测试
        when(repository.listRecentForSummaries(any(), anyInt(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new LinkedHashMap<>());
    }

    @Test
    @DisplayName("同参数重复调用只回源一次（60s 缓存命中，不再 4.4s 全量查询）")
    void repeatedCallHitsCache() {
        service.listCameraSummaries(1, null, null, null, null, null, null, null, null, null, null, null, null);
        service.listCameraSummaries(1, null, null, null, null, null, null, null, null, null, null, null, null);
        service.listCameraSummaries(1, null, null, null, null, null, null, null, null, null, null, null, null);

        verify(repository, times(1)).listCameraSummaries(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("不同筛选参数各自回源（缓存键隔离，不串数据）")
    void differentParamsLoadSeparately() {
        service.listCameraSummaries(1, "CAM1", null, null, null, null, null, null, null, null, null, null, null);
        service.listCameraSummaries(1, "CAM2", null, null, null, null, null, null, null, null, null, null, null);

        verify(repository, times(2)).listCameraSummaries(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("refresh=true 强制回源（页面「刷新」按钮不被缓存挡住）")
    void refreshBypassesCache() {
        service.listCameraSummaries(1, null, null, null, null, null, null, null, null, null, null, null, null);
        service.listCameraSummaries(1, null, null, null, null, null, null, null, null, null, null, null, Boolean.TRUE);
        service.listCameraSummaries(1, null, null, null, null, null, null, null, null, null, null, null, Boolean.TRUE);

        verify(repository, times(3)).listCameraSummaries(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("返回值非空且字段来自仓储")
    void returnsRepositoryRows() {
        List<Map<String, Object>> r = service.listCameraSummaries(1, null, null, null, null, null,
                null, null, null, null, null, null, null);
        assertEquals(1, r.size());
        assertEquals("CAM1", r.get(0).get("cameraId"));
    }
}
