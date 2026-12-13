package com.wms.device.app;

import com.wms.device.api.vo.ServerMetricsVO;

/**
 * 服务器资源指标采集服务。
 *
 * <p>实现要点见 {@link com.wms.service.impl.ServerMetricsServiceImpl}。
 */
public interface IServerMetricsService {

    /**
     * 取得当前服务器指标快照（含内存缓存的历史采样点）。
     *
     * @return 指标快照；采集器尚未完成首次采集时，各指标字段为空
     */
    ServerMetricsVO getMetrics();

    /**
     * 取得指定时间窗口的历史指标。
     *
     * <p>原始缓存按采集间隔（默认 5 秒）保存，直接返回 24 小时会有 1.7 万点，
     * 既撑爆图表也让每次 5 秒轮询传输几 MB。本方法按窗口降采样到约 120 点：
     * 10m 用原始点、1h 按 30 秒、6h 按 3 分钟、24h 按 12 分钟聚合。
     * 无法识别的 window 退回原始历史。
     *
     * @param window 10m / 1h / 6h / 24h，null 或空表示原始历史
     */
    ServerMetricsVO getMetrics(String window);

    /**
     * 立即执行一次采集并返回结果。
     *
     * <p>正常情况下由定时任务驱动，接口只读缓存；
     * 该方法用于测试与「手动刷新」场景。
     *
     * @return 本次采集结果
     */
    ServerMetricsVO collectNow();
}
