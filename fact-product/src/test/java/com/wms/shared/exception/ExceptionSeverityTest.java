package com.wms.shared.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link ExceptionSeverity} 契约测试（2026-12-08）。
 *
 * <p>锁住两件容易被后续改动破坏的事：
 * <ul>
 *   <li>排序权重必须与 SQL 里的 {@code FIELD(severity,'CRITICAL','HIGH','WARNING','INFO')} 一致 ——
 *       列表默认「级别优先 + 时间倒序」，权重错位会让高危事件沉底；</li>
 *   <li>未知/旧表级别必须兜底而不是抛异常 ——
 *       迁移进来的历史数据带 MEDIUM/LOW，解析失败会让整个列表查询炸掉。</li>
 * </ul>
 */
class ExceptionSeverityTest {

    @Test
    @DisplayName("排序权重：CRITICAL 最前，INFO 最后")
    void weightOrderMatchesSqlField() {
        assertEquals(0, ExceptionSeverity.CRITICAL.weight());
        assertEquals(1, ExceptionSeverity.HIGH.weight());
        assertEquals(2, ExceptionSeverity.WARNING.weight());
        assertEquals(3, ExceptionSeverity.INFO.weight());
    }

    @Test
    @DisplayName("权重严格递增（与 SQL FIELD 顺序一致）")
    void weightsAreStrictlyIncreasing() {
        ExceptionSeverity[] all = ExceptionSeverity.values();
        for (int i = 1; i < all.length; i++) {
            org.junit.jupiter.api.Assertions.assertTrue(
                    all[i - 1].weight() < all[i].weight(),
                    all[i - 1] + " 必须排在 " + all[i] + " 之前");
        }
    }

    @Test
    @DisplayName("解析：标准值原样返回（大小写不敏感）")
    void parseStandardValues() {
        assertEquals(ExceptionSeverity.CRITICAL, ExceptionSeverity.parse("CRITICAL"));
        assertEquals(ExceptionSeverity.HIGH, ExceptionSeverity.parse("high"));
        assertEquals(ExceptionSeverity.WARNING, ExceptionSeverity.parse(" Warning "));
        assertEquals(ExceptionSeverity.INFO, ExceptionSeverity.parse("INFO"));
    }

    @Test
    @DisplayName("解析：旧表级别 MEDIUM→WARNING、LOW→INFO（存量迁移兼容）")
    void parseLegacyValues() {
        assertEquals(ExceptionSeverity.WARNING, ExceptionSeverity.parse("MEDIUM"));
        assertEquals(ExceptionSeverity.INFO, ExceptionSeverity.parse("LOW"));
    }

    @Test
    @DisplayName("解析：null 与未知值兜到 WARNING，绝不抛异常")
    void parseUnknownFallsBackToWarning() {
        assertEquals(ExceptionSeverity.WARNING, ExceptionSeverity.parse(null));
        assertEquals(ExceptionSeverity.WARNING, ExceptionSeverity.parse(""));
        assertEquals(ExceptionSeverity.WARNING, ExceptionSeverity.parse("BOGUS"));
        // 脏数据不能让整个列表查询失败
        assertEquals(ExceptionSeverity.WARNING, ExceptionSeverity.parse("0"));
    }

    @Test
    @DisplayName("解析结果永不为 null（RowMapper 依赖这一点）")
    void parseNeverReturnsNull() {
        String[] inputs = {null, "", "  ", "CRITICAL", "x", "NULL", "null"};
        for (String in : inputs) {
            org.junit.jupiter.api.Assertions.assertNotNull(ExceptionSeverity.parse(in),
                    "输入 [" + in + "] 解析出了 null");
        }
    }

    @Test
    @DisplayName("枚举值数量固定为 4（新增需同步 DDL 注释与前端字典）")
    void enumSizeIsFour() {
        assertEquals(4, ExceptionSeverity.values().length);
    }

    @Test
    @DisplayName("ExceptionCategory 固定五类（对应前端五个 tab，2026-12-08 扩展）")
    void categoryHasFiveValues() {
        assertEquals(5, ExceptionCategory.values().length);
        assertEquals(ExceptionCategory.SERVER, ExceptionCategory.valueOf("SERVER"));
        assertEquals(ExceptionCategory.CAMERA, ExceptionCategory.valueOf("CAMERA"));
        assertEquals(ExceptionCategory.IMAGE, ExceptionCategory.valueOf("IMAGE"));
        assertEquals(ExceptionCategory.BUSINESS, ExceptionCategory.valueOf("BUSINESS"));
        assertEquals(ExceptionCategory.SECURITY, ExceptionCategory.valueOf("SECURITY"));
    }

    @Test
    @DisplayName("ExceptionEvent.toMap 保留 null 值（前端据 null 区分「无数据」与 0）")
    void toMapKeepsNulls() {
        ExceptionEvent e = new ExceptionEvent();
        Map<String, Object> m = e.toMap();
        assertNull(m.get("eventId"));
        assertNull(m.get("category"));
        assertNull(m.get("firstSeenAt"));
        // 关键：null 不能被吞成空串，否则前端分不清「没有时间」与「1970」
        org.junit.jupiter.api.Assertions.assertTrue(m.containsKey("lastSeenAt"));
        assertNull(m.get("lastSeenAt"));
    }
}
