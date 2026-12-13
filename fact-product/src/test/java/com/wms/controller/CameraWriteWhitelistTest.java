package com.wms.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.analytics.api.CameraDashboardController;
import com.wms.device.app.CameraDirectory;
import com.wms.device.app.ICameraStatusService;
import com.wms.device.domain.model.CameraStatus;
import com.wms.device.infra.mapper.CameraStatusMapper;
import com.wms.masterdata.app.IDimProductionLineService;
import com.wms.masterdata.app.IDimWorkstationService;
import com.wms.masterdata.domain.model.DimProductionLine;
import com.wms.masterdata.domain.model.DimWorkstation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;


import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 相机写端点字段白名单契约测试（2026-12-13）。
 *
 * <p>背景：{@code POST/PUT /api/cameras} 直接 {@code @RequestBody CameraStatus} 吃整个实体，
 * 服务端原本没有字段级约束 —— 任何调用方都能把 {@code totalCount=999999}、
 * {@code cpuUsage=0}、{@code lastHeartbeatAt=now}、{@code latestImagePath} 写进库。
 * 这些列是看板「在线判定 / 良率 / 检测总数 / 资源占用 / 缩略图」的全部依据，
 * 一旦被非上报链路改写，看板就在显示假数据，而且没有任何报错。
 *
 * <p>本类冻结以下三条：
 * <ul>
 *   <li>update 请求里的运行态字段一律被清空（null 不进 UPDATE，等于「无权修改」）；</li>
 *   <li>update 请求里的 {@code status} 同样被清空 —— 改个名字不能改在线状态；</li>
 *   <li>create 请求里的统计字段同样不落库，但 {@code status} 保留调用方给定的初始值。</li>
 * </ul>
 *
 * <p>这些断言失败 = 写端点重新变成「谁都能改看板数字」，必须停。
 */
@ExtendWith(MockitoExtension.class)
class CameraWriteWhitelistTest {

    private final ObjectMapper om = new ObjectMapper();

    @Mock
    private ICameraStatusService cameraStatusService;
    @Mock
    private CameraStatusMapper cameraStatusMapper;
    @Mock
    private IDimWorkstationService workstationService;
    @Mock
    private IDimProductionLineService lineService;
    @Mock
    private CameraDirectory cameraDirectory;
    @Mock
    private com.wms.system.app.LicenseService licenseService;

    @InjectMocks
    private CameraDashboardController controller;

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private void stubRelation() {
        lenient().when(licenseService.checkCameraQuota(anyInt())).thenReturn(null);

        DimWorkstation station = new DimWorkstation();
        station.setStationId(14);
        station.setStationName("CV1");
        station.setLineId(3);
        lenient().when(workstationService.getById(14)).thenReturn(station);

        DimProductionLine line = new DimProductionLine();
        line.setLineId(3);
        line.setFactoryId(1);
        lenient().when(lineService.getById(3)).thenReturn(line);
    }

    /** 合法配置字段 + 一堆「看板运行态」脏字段，模拟脚本或误带整行的客户端。 */
    private Map<String, Object> dirtyBody(String code) {
        Map<String, Object> body = new HashMap<>();
        body.put("cameraName", "CV1_Cam1");
        body.put("cameraCode", code);
        body.put("lineId", 3);
        body.put("workstationId", 14);
        // ↓ 以下全部由心跳/上传链路维护，写端点必须拒绝
        body.put("status", "RUNNING");
        body.put("cpuUsage", 0);
        body.put("memoryUsage", 0);
        body.put("temperature", 0);
        body.put("okCount", 111111);
        body.put("ngCount", 0);
        body.put("totalCount", 999999);
        body.put("yieldRate", 100);
        body.put("recognizeCount", 888888);
        body.put("correctCount", 888888);
        body.put("abnormalCount", 0);
        body.put("latestImagePath", "/api/v1/defect-images/file/fake/not-exist.jpg");
        body.put("errorMessage", "被篡改");
        return body;
    }

    @Test
    @DisplayName("update: 运行态字段与 status 全部被清空（null 不进 UPDATE）")
    void updateStripsRuntimeFields() throws Exception {
        CameraStatus existing = new CameraStatus();
        existing.setId(9L);
        existing.setCameraCode("DA8119489");
        existing.setCameraName("CV1_Cam1");
        existing.setLineId(3);
        existing.setWorkstationId(14);
        existing.setIsActive(1);
        existing.setCameraType("REAL");
        existing.setStatus("OFFLINE");
        when(cameraStatusMapper.selectById(9L)).thenReturn(existing);

        stubRelation();
        when(cameraStatusMapper.selectOne(any())).thenReturn(null);
        when(cameraDirectory.countDimCameraByCodeExcept(anyString(), anyLong())).thenReturn(0);

        mvc().perform(put("/api/cameras/9")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(dirtyBody("DA8119489"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<CameraStatus> captor = ArgumentCaptor.forClass(CameraStatus.class);
        verify(cameraStatusMapper).updateById(captor.capture());
        CameraStatus written = captor.getValue();

        // 运行态：全部为 null
        assertNull(written.getStatus(), "status 只能由心跳写入：编辑不许把离线相机改成在线");
        assertNull(written.getCpuUsage(), "cpuUsage 只能由心跳写入");
        assertNull(written.getMemoryUsage(), "memoryUsage 只能由心跳写入");
        assertNull(written.getTemperature(), "temperature 只能由心跳写入");
        assertNull(written.getOkCount(), "okCount 只能由上传链路写入");
        assertNull(written.getNgCount(), "ngCount 只能由上传链路写入");
        assertNull(written.getTotalCount(), "totalCount 只能由上传链路写入");
        assertNull(written.getYieldRate(), "yieldRate 只能由上传链路写入");
        assertNull(written.getRecognizeCount(), "recognizeCount 只能由上报链路写入");
        assertNull(written.getCorrectCount(), "correctCount 只能由上报链路写入");
        assertNull(written.getAbnormalCount(), "abnormalCount 只能由上报链路写入");
        assertNull(written.getLatestImagePath(), "latestImagePath 只能由上传成功链路写入");
        assertNull(written.getErrorMessage(), "errorMessage 只能由心跳写入");
        assertNull(written.getLastHeartbeatAt(), "lastHeartbeatAt 只能由心跳写入");
        assertNull(written.getLastUploadAt(), "lastUploadAt 只能由上传链路写入");
        assertNull(written.getExpectedUploadP90Seconds(), "p90 是统计值，不可手填");

        // 配置字段：必须原样保留，否则编辑功能就断了
        assertEquals(9L, written.getId());
        assertEquals("CV1_Cam1", written.getCameraName());
        assertEquals("DA8119489", written.getCameraCode());
        assertEquals(Integer.valueOf(3), written.getLineId());
        assertEquals(Integer.valueOf(14), written.getWorkstationId());
        assertEquals(Integer.valueOf(1), written.getIsActive());
        assertEquals("REAL", written.getCameraType());
    }

    @Test
    @DisplayName("create: 统计字段不落库，但 status 保留调用方给的初始值")
    void createStripsRuntimeFieldsButKeepsStatus() throws Exception {
        stubRelation();
        when(cameraStatusMapper.selectOne(any())).thenReturn(null);
        when(cameraDirectory.countDimCameraByCode(anyString())).thenReturn(0);

        mvc().perform(post("/api/cameras")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(dirtyBody("ZZTEST-CAM-W"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<CameraStatus> captor = ArgumentCaptor.forClass(CameraStatus.class);
        verify(cameraStatusMapper).insert(captor.capture());
        CameraStatus written = captor.getValue();

        assertNull(written.getTotalCount(), "新增不许自带检测总数");
        assertNull(written.getOkCount(), "新增不许自带 OK 数");
        assertNull(written.getYieldRate(), "新增不许自带良率");
        assertNull(written.getCpuUsage(), "新增不许自带 CPU 快照");
        assertNull(written.getLatestImagePath(), "新增不许自带缩略图路径");
        assertNull(written.getLastHeartbeatAt(), "新增不许自带心跳时间");
        assertNull(written.getErrorMessage(), "新增不许自带故障信息");

        // 初始状态是合法的建档字段（缺省 RUNNING 由 create 自己补），保留
        assertEquals("RUNNING", written.getStatus());
        assertEquals("ZZTEST-CAM-W", written.getCameraCode());
        assertEquals(Integer.valueOf(3), written.getLineId());
    }
}
