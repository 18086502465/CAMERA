package com.wms.defect.app;

import com.wms.defect.api.dto.DefectImageUploadResultDTO;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface IDefectImageService {
    DefectImageUploadResultDTO upload(MultipartFile[] files, String metadataJson, String authorization, String deviceId);

    List<Map<String, Object>> listRecent(Integer limit, String cameraId, String cameraName,
                                         Integer factoryId, Integer lineId, Integer stationId,
                                         String keyword, String severity, String defectType,
                                         String resolution, LocalDateTime startTime, LocalDateTime endTime);

    /**
     * 按相机聚合图片统计与最近图片。
     *
     * @param refresh {@code true} = 跳过短缓存强制回源（页面「刷新」按钮用）；
     *                {@code false/null} = 允许命中 60 秒缓存（30 秒轮询用，避免每次轮询都跑全量聚合）
     */
    List<Map<String, Object>> listCameraSummaries(Integer latestLimit, String cameraId, String cameraName,
                                                  Integer factoryId, Integer lineId, Integer stationId,
                                                  String keyword, String severity, String defectType,
                                                  String resolution, LocalDateTime startTime, LocalDateTime endTime,
                                                  Boolean refresh);

    Map<String, Object> listHistoryPage(Integer page, Integer size, String cameraId, String cameraName,
                                        Integer factoryId, Integer lineId, Integer stationId,
                                        String keyword, String severity, String defectType,
                                        String resolution, LocalDateTime startTime, LocalDateTime endTime);

    ResponseEntity<Resource> loadImage(String relativePath, HttpServletRequest request);

    /**
     * 图像记录页的筛选下拉选项，取自实际上报数据。
     *
     * @return {@code defectTypes}（类型名+张数）与 {@code resolutions}（分辨率+张数）
     */
    Map<String, Object> listFilterOptions();
}
