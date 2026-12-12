package com.wms.analytics.report.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 口径基线单元测试（2026-12-12 新增）。
 *
 * <p>为什么这几个方法值得单独测：它们是<b>所有报表数字的唯一来源</b>，
 * 一旦漂移，页面上每个数都会跟着错，而且错得很隐蔽
 * （比如 detect=0 返回 0 而不是 null，页面显示「0‰」，看起来像质量极好）。
 *
 * <p>测试的取值全部来自实库 2026-12-11 的真实数据，不是编的：
 * ZK65 当日 detect=1921653、ng=8821 → 应为 4.59‰。
 */
class ReportCaliberTest {

    @Test
    @DisplayName("NG率：detect=0 返回 null（不是 0）")
    void rateIsNullWhenNoData() {
        assertNull(ReportCaliber.ngRateKilo(0, 0),
                "无数据必须是 null —— 返回 0 会被读成「质量完美」，比缺数更危险");
        assertNull(ReportCaliber.ngRateKilo(100, 0));
    }

    @Test
    @DisplayName("NG率：实库数值复算")
    void rateMatchesRealData() {
        // 2026-12-11 ZK65：Σdetect=1,921,653 Σng=8,821 → 4.59‰
        assertEquals(4.59, ReportCaliber.ngRateKilo(8821, 1921653), 0.001);
        // 全零 NG
        assertEquals(0.0, ReportCaliber.ngRateKilo(0, 1000), 0.0001);
        // 全 NG
        assertEquals(1000.0, ReportCaliber.ngRateKilo(1000, 1000), 0.0001);
    }

    @Test
    @DisplayName("差异率：对称 —— 换个方向同一条线不该一个告警一个不告警")
    void relativeDiffIsSymmetric() {
        double ab = ReportCaliber.relativeDiffPct(10, 12);
        double ba = ReportCaliber.relativeDiffPct(12, 10);
        assertEquals(ab, ba, 1e-9);
        // |10-12| / ((10+12)/2) = 2/11 = 18.18%
        assertEquals(18.18, ab, 0.01);
    }

    @Test
    @DisplayName("差异率：一端为 0 按 100% 处理；两端为 0 按 0")
    void relativeDiffEdgeCases() {
        assertEquals(0.0, ReportCaliber.relativeDiffPct(0, 0), 1e-9);
        assertEquals(100.0, ReportCaliber.relativeDiffPct(0, 50), 1e-9);
        assertEquals(100.0, ReportCaliber.relativeDiffPct(50, 0), 1e-9);
    }

    @Test
    @DisplayName("缺陷密度：image=0 返回 null")
    void densityNullWhenNoImage() {
        assertNull(ReportCaliber.defectDensity(10, 0));
        assertEquals(2.5, ReportCaliber.defectDensity(25, 10), 1e-9);
    }

    @Test
    @DisplayName("区间收敛：起止倒置自动交换")
    void clampSwapsReversedRange() {
        LocalDate a = LocalDate.of(2026, 12, 1);
        LocalDate b = LocalDate.of(2026, 12, 11);
        LocalDate[] r = ReportCaliber.clampRange(b, a);
        assertEquals(a, r[0]);
        assertEquals(b, r[1]);
    }

    @Test
    @DisplayName("区间收敛：超过 MAX_RANGE_DAYS 截断尾部（保留靠近 end 的近期数据）")
    void clampTruncatesToTail() {
        LocalDate end = LocalDate.of(2026, 12, 11);
        LocalDate start = end.minusDays(730);
        LocalDate[] r = ReportCaliber.clampRange(start, end);
        assertEquals(end, r[1], "end 不能被改");
        long span = java.time.temporal.ChronoUnit.DAYS.between(r[0], r[1]) + 1;
        assertEquals(ReportCaliber.MAX_RANGE_DAYS, span,
                "跨度应被收敛到上限天数，且是砍掉远端而不是近端");
    }

    @Test
    @DisplayName("日期解析：脏参数静默回退，不抛异常")
    void parseDateFallsBack() {
        LocalDate fallback = LocalDate.of(2026, 1, 1);
        assertEquals(fallback, ReportCaliber.parseDate(null, fallback));
        assertEquals(fallback, ReportCaliber.parseDate("", fallback));
        assertEquals(fallback, ReportCaliber.parseDate("2026-13-45", fallback));
        assertEquals(fallback, ReportCaliber.parseDate("not-a-date", fallback));
        assertEquals(LocalDate.of(2026, 12, 11), ReportCaliber.parseDate("2026-12-11", fallback));
    }

    @Test
    @DisplayName("月份解析与天数")
    void parseMonthAndDays() {
        YearMonth m = YearMonth.of(2024, 2);
        assertEquals(29, ReportCaliber.daysOfMonth(m), "闰年 2 月应为 29 天");
        assertEquals(YearMonth.of(2026, 12), ReportCaliber.parseMonth("2026-12", null));
        assertNull(ReportCaliber.parseMonth("2026-99", null));
    }

    @Test
    @DisplayName("口径版本号锁定：改口径必须显式 +1")
    void caliberVersionIsPinned() {
        // 这个断言是「改口径时会被迫看见这里」的护栏：
        // 如果有人改了指标定义却忘了升版本，历史快照会和新口径混在一起。
        assertEquals(2, ReportCaliber.CURRENT_VERSION);
    }

    @Test
    @DisplayName("SQL 片段：伪影过滤必须排除 ok=0 且 ng=0 的行")
    void artifactFilterExpression() {
        String f = ReportCaliber.artifactFilter("q");
        assertTrue(f.contains("q.detect_count > 0"), "应限定 detect>0");
        assertTrue(f.contains("q.ok_count = 0"), "应限定 ok=0");
        assertTrue(f.contains("q.ng_count = 0"), "应限定 ng=0");
    }

    // ==================== 趋势点最小样本门槛（2026-12-12 补） ====================

    @Test
    @DisplayName("趋势点：样本不足返回 null，不得算出 1000‰ 把 Y 轴拉爆")
    void trendRateSkipsTinySample() {
        // 1 台检测 1 台 NG —— 数值是真的 1000‰，但放进折线会让正常值贴底不可见
        assertNull(ReportCaliber.ngRateKiloForTrend(1, 1));
        assertNull(ReportCaliber.ngRateKiloForTrend(3, 50));
        // 门槛边界的下沿仍然不出点
        assertNull(ReportCaliber.ngRateKiloForTrend(1, ReportCaliber.MIN_RATE_SAMPLE - 1));
        // 刚好达到门槛才开始画
        assertEquals(10.0, ReportCaliber.ngRateKiloForTrend(1, ReportCaliber.MIN_RATE_SAMPLE));
    }

    @Test
    @DisplayName("趋势门槛不得改动汇总口径：合计仍按全量算")
    void trendGuardDoesNotAffectAggregate() {
        // 同一组数：汇总口径有值，趋势口径可能为 null —— 两者必须分开，不能混用
        assertEquals(1000.0, ReportCaliber.ngRateKilo(1, 1));
        assertNull(ReportCaliber.ngRateKiloForTrend(1, 1));
        // 大样本时两者相等（证明门槛只在边界处起作用）
        assertEquals(ReportCaliber.ngRateKilo(8821, 1921653),
                ReportCaliber.ngRateKiloForTrend(8821, 1921653));
    }
}
