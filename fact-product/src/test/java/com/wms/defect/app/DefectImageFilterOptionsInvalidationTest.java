package com.wms.defect.app;

import com.wms.defect.api.dto.DefectImageUploadMetadataDTO;
import com.wms.defect.infra.repository.DefectImageRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 筛选候选缓存失效条件（2026-12-08 性能修复）。
 *
 * <p>冻结点：已知缺陷类型/分辨率随图片上传**不得**击穿 5min 缓存
 * （现场 1.2 万张/天，原实现每张图失效一次 → 页面首调 1.34–1.63s）；
 * 只有真正的新类型/新分辨率才需要立即重算，否则下拉候选会漏项。
 */
@ExtendWith(MockitoExtension.class)
class DefectImageFilterOptionsInvalidationTest {

    @Mock
    private DefectImageRepository repository;

    @InjectMocks
    private DefectImageServiceImpl service;

    private static Map<String, Object> option(String key, String value) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put(key, value);
        return item;
    }

    private static DefectImageUploadMetadataDTO.DefectMetadata defect(String type) {
        DefectImageUploadMetadataDTO.DefectMetadata d = new DefectImageUploadMetadataDTO.DefectMetadata();
        d.setType(type);
        return d;
    }

    /** 预置缓存：已知候选 = 接头 / 1000x800 */
    private void seedCache() {
        when(repository.listDefectTypeOptions())
                .thenReturn(Collections.singletonList(option("defectType", "接头")));
        when(repository.listResolutionOptions())
                .thenReturn(Collections.singletonList(option("resolution", "1000x800")));
        service.listFilterOptions();
    }

    @Test
    @DisplayName("已知类型 + 已知分辨率：上传后缓存继续命中，不重复查库")
    void knownValuesDoNotInvalidate() {
        seedCache();

        service.invalidateFilterOptionsIfNeeded(1000, 800,
                Collections.singletonList(defect("接头")));
        service.listFilterOptions();

        verify(repository, times(1)).listDefectTypeOptions();
        verify(repository, times(1)).listResolutionOptions();
    }

    @Test
    @DisplayName("新缺陷类型：立即失效，下次请求重取候选")
    void newDefectTypeInvalidates() {
        seedCache();

        service.invalidateFilterOptionsIfNeeded(1000, 800,
                Collections.singletonList(defect("小污点")));
        service.listFilterOptions();

        verify(repository, times(2)).listDefectTypeOptions();
        verify(repository, times(2)).listResolutionOptions();
    }

    @Test
    @DisplayName("新分辨率：立即失效，下次请求重取候选")
    void newResolutionInvalidates() {
        seedCache();

        service.invalidateFilterOptionsIfNeeded(2000, 2500,
                Collections.singletonList(defect("接头")));
        service.listFilterOptions();

        verify(repository, times(2)).listDefectTypeOptions();
        verify(repository, times(2)).listResolutionOptions();
    }

    @Test
    @DisplayName("冷缓存10并发只重算一次（单飞锁，避免10份相同全表JOIN同时压库）")
    void concurrentColdLoadComputesOnce() throws Exception {
        when(repository.listDefectTypeOptions()).thenAnswer(inv -> {
            Thread.sleep(100); // 放大重算窗口，让无锁实现必然重复查库
            return Collections.emptyList();
        });
        when(repository.listResolutionOptions()).thenReturn(Collections.emptyList());

        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return service.listFilterOptions();
            }));
        }
        start.countDown();
        for (Future<Map<String, Object>> f : futures) f.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        verify(repository, times(1)).listDefectTypeOptions();
        verify(repository, times(1)).listResolutionOptions();
    }

    @Test
    @DisplayName("缓存尚未加载时无需失效；首次查询就是全量")
    void unloadedCacheNeedsNoInvalidation() {
        service.invalidateFilterOptionsIfNeeded(1000, 800,
                Collections.singletonList(defect("接头")));

        when(repository.listDefectTypeOptions()).thenReturn(Collections.emptyList());
        when(repository.listResolutionOptions()).thenReturn(Collections.emptyList());
        Map<String, Object> first = service.listFilterOptions();
        Map<String, Object> second = service.listFilterOptions();

        assertEquals(first, second);
        verify(repository, times(1)).listDefectTypeOptions();
        verify(repository, times(1)).listResolutionOptions();
    }
}
