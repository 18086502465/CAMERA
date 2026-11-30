package com.wms.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.masterdata.api.DimProductionLineController;
import com.wms.masterdata.app.IDimProductionLineService;
import com.wms.masterdata.domain.model.DimProductionLine;
import com.wms.masterdata.infra.repository.MasterDataRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 新增产线唯一键冲突修复的回归测试（2026-11-30 现场 ZK19 事故）。
 *
 * <p>现场现象：重建一条此前被逻辑删除的产线时，{@code uk_factory_line_code(factory_id,line_code)}
 * 仍占用编码 → INSERT 抛 DuplicateKeyException → 前端只显示「数据访问层异常」。
 * 本测试冻结修复后的三档行为：复活已删 / 拒绝有效重复 / 正常新增，
 * 以及并发竞态下不再泄漏底层异常文案。
 */
@ExtendWith(MockitoExtension.class)
class ProductionLineCreateTest {

    private final ObjectMapper om = new ObjectMapper();

    @Mock
    private IDimProductionLineService lineService;

    @Mock
    private MasterDataRepository masterDataRepository;

    @InjectMocks
    private DimProductionLineController controller;

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private Map<String, Object> body(String name, String code) {
        Map<String, Object> m = new HashMap<>();
        m.put("factoryId", 3);
        m.put("lineName", name);
        m.put("lineCode", code);
        return m;
    }

    @Test
    @DisplayName("已逻辑删除的同编码产线 → 原位复活，不 INSERT，提示可读")
    void softDeletedLineIsRevived() throws Exception {
        DimProductionLine deleted = new DimProductionLine();
        deleted.setLineId(4);
        deleted.setFactoryId(3);
        deleted.setLineCode("ZK19");
        deleted.setLineName("ZK19");
        deleted.setIsDeleted(1);

        when(lineService.findByFactoryAndCodeIncludingDeleted(3, "ZK19")).thenReturn(deleted);
        when(lineService.reviveLine(4, "ZK19", null)).thenReturn(true);

        mvc().perform(post("/api/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("ZK19", "ZK19"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value("创建成功（已恢复原有产线）"));

        verify(lineService).reviveLine(eq(4), eq("ZK19"), isNull());
        verify(lineService, never()).saveLine(any());
    }

    @Test
    @DisplayName("有效的同编码产线 → 业务提示，不 INSERT / 不复活")
    void activeDuplicateIsFriendlyRejected() throws Exception {
        DimProductionLine active = new DimProductionLine();
        active.setLineId(5);
        active.setFactoryId(3);
        active.setLineCode("ZK23");
        active.setIsDeleted(0);

        when(lineService.findByFactoryAndCodeIncludingDeleted(3, "ZK23")).thenReturn(active);

        mvc().perform(post("/api/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("ZK23", "ZK23"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("产线编码已存在：同一工厂下编码唯一，请换一个编码"));

        verify(lineService, never()).saveLine(any());
        verify(lineService, never()).reviveLine(any(), any(), any());
    }

    @Test
    @DisplayName("新编码 → 正常 INSERT")
    void newLineIsSaved() throws Exception {
        mvc().perform(post("/api/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("ZK20", " ZK20 "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value("创建成功"));

        verify(lineService).findByFactoryAndCodeIncludingDeleted(3, "ZK20");
        verify(lineService).saveLine(any());
    }

    @Test
    @DisplayName("并发竞态撞唯一键 → 仍返回业务提示，不泄漏数据访问层异常")
    void concurrentDuplicateKeyIsFriendly() throws Exception {
        doThrow(new DuplicateKeyException("Duplicate entry '3-ZK19'"))
                .when(lineService).saveLine(any());

        mvc().perform(post("/api/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("ZK19", "ZK19"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("产线编码已存在：同一工厂下编码唯一，请换一个编码"));
    }

    @Test
    @DisplayName("缺工厂或编码 → 参数提示，不打数据库")
    void missingRequiredFields() throws Exception {
        Map<String, Object> bad = new HashMap<>();
        bad.put("lineName", "ZK19");

        mvc().perform(post("/api/lines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(bad)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("所属工厂与产线编码不能为空"));

        verify(lineService, never()).findByFactoryAndCodeIncludingDeleted(any(), any());
        verify(lineService, never()).saveLine(any());
    }
}
