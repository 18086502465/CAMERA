package com.wms.analytics.api;

import com.wms.analytics.app.LineAnalyticsQueryService;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * line-summary 缓存键精度契约。
 *
 * <p>背景：前端默认时间范围的 end 取「当前秒」，后端缓存键原本也精确到秒
 * → 每次刷新页面都是新 key，TTL 从未命中，实测近 7 天每次重算 3.65s。
 *
 * <p>冻结点（2026-11-21 分钟桶 → 2026-12-21 第 0 层纠错为 5 分钟桶）：
 * <b>同一 5 分钟桶内不同秒、不同分钟都共用 key；跨桶必须换 key</b>。桶内跨分钟共用键
 * 正是冷查频次降 5 倍的核心。SQL 仍用原始秒级时间，本测试只锁缓存键，不碰统计口径。
 */
class SummaryCacheKeyMinuteTest {

    @Test
    @DisplayName("缓存键：end 归一化到 5 分钟桶，同桶内不同秒/分钟共用 key，跨桶换 key")
    void cacheKeyTruncatesEndToBucket() throws Exception {
        LineAnalyticsQueryService service = new LineAnalyticsQueryService(
                null, null, null, null, null, false);
        Method method = LineAnalyticsQueryService.class.getDeclaredMethod("summaryCacheKey",
                LocalDateTime.class, LocalDateTime.class, Long.class, Long.class,
                List.class, Long.class, List.class,
                Long.class, Long.class, Long.class, Long.class,
                String.class, String.class, String.class);
        method.setAccessible(true);

        Object[] args = {
                LocalDateTime.of(2026, 11, 21, 0, 0), null, null, null,
                Collections.emptyList(), null, Collections.emptyList(),
                null, null, null, null, null, null, null
        };
        // 12:45:37 与 12:45:58 同在 12:45 桶（45/5=9）
        args[1] = LocalDateTime.of(2026, 11, 21, 12, 45, 37);
        String first = (String) method.invoke(service, args);
        args[1] = LocalDateTime.of(2026, 11, 21, 12, 45, 58);
        String sameBucketDifferentSecond = (String) method.invoke(service, args);
        // 12:46:01 仍在 12:45 桶（46/5=9）——桶内跨分钟共用键是降频 5 倍的核心
        args[1] = LocalDateTime.of(2026, 11, 21, 12, 46, 1);
        String sameBucketDifferentMinute = (String) method.invoke(service, args);
        // 12:50:01 进入 12:50 桶（50/5=10）——跨桶必须换键
        args[1] = LocalDateTime.of(2026, 11, 21, 12, 50, 1);
        String nextBucket = (String) method.invoke(service, args);

        assertEquals(first, sameBucketDifferentSecond, "同桶不同秒必须命中同一缓存键");
        assertEquals(first, sameBucketDifferentMinute, "同桶跨分钟必须命中同一缓存键（降频 5 倍核心）");
        assertNotEquals(first, nextBucket, "跨桶必须换键，避免跨桶数据混用");
    }
}
