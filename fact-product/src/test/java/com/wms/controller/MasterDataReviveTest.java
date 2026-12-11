package com.wms.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.masterdata.api.DimFactoryController;
import com.wms.masterdata.api.DimWorkstationController;
import com.wms.masterdata.app.IDimFactoryService;
import com.wms.masterdata.app.IDimWorkstationService;
import com.wms.masterdata.domain.model.DimFactory;
import com.wms.masterdata.domain.model.DimWorkstation;
import com.wms.masterdata.infra.repository.MasterDataRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
 * 工厂 / 工位「逻辑删除 + 唯一键不含 is_deleted」撞键修复的回归测试（2026-12-11）。
 *
 * <p>与产线 ZK19（{@code ProductionLineCreateTest}）同构：重建一条已逻辑删除的记录时，
 * 唯一键仍占用编码 → INSERT 抛 DuplicateKeyException → 全局翻成「数据访问层异常」。
 * 本测试冻结三档行为：已删原位复活 / 有效重复业务提示 / 新编码 INSERT，以及并发兜底。
 */
@ExtendWith(MockitoExtension.class)
class MasterDataReviveTest {

    private final ObjectMapper om = new ObjectMapper();

    // ---------------- 工厂 ----------------
    @Mock
    private IDimFactoryService factoryService;
    @Mock
    private MasterDataRepository factoryRepo;
    @InjectMocks
    private DimFactoryController factoryController;

    // ---------------- 工位 ----------------
    @Mock
    private IDimWorkstationService workstationService;
    @Mock
    private MasterDataRepository workstationRepo;
    @InjectMocks
    private DimWorkstationController workstationController;

    private MockMvc factoryMvc() {
        return MockMvcBuilders.standaloneSetup(factoryController).build();
    }

    private MockMvc workstationMvc() {
        return MockMvcBuilders.standaloneSetup(workstationController).build();
    }

    private Map<String, Object> factoryBody(String name, String code) {
        Map<String, Object> m = new HashMap<>();
        m.put("factoryName", name);
        m.put("factoryCode", code);
        return m;
    }

    private Map<String, Object> workstationBody(String name, String code) {
        Map<String, Object> m = new HashMap<>();
        m.put("lineId", 9);
        m.put("stationName", name);
        m.put("stationCode", code);
        return m;
    }

    @Nested
    @DisplayName("工厂")
    class Factory {

        @Test
        @DisplayName("已删同编码 → 原位复活，不 INSERT")
        void deletedFactoryRevived() throws Exception {
            DimFactory deleted = new DimFactory();
            deleted.setFactoryId(7);
            deleted.setFactoryCode("FACT001");
            deleted.setCompanyId(1);
            deleted.setIsDeleted(1);

            when(factoryService.findByFactoryName("一号工厂")).thenReturn(null);
            when(factoryService.findByCodeIncludingDeleted("FACT001")).thenReturn(deleted);
            when(factoryService.reviveFactory(7, "一号工厂", 1, null)).thenReturn(true);

            factoryMvc().perform(post("/api/factories")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(factoryBody("一号工厂", "FACT001"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").value("创建成功（已恢复原有工厂）"));

            verify(factoryService).reviveFactory(eq(7), eq("一号工厂"), eq(1), isNull());
            verify(factoryService, never()).saveFactory(any());
        }

        @Test
        @DisplayName("有效同编码 → 业务提示，不 INSERT / 不复活")
        void activeFactoryRejected() throws Exception {
            DimFactory active = new DimFactory();
            active.setFactoryId(8);
            active.setFactoryCode("FACT002");
            active.setIsDeleted(0);

            when(factoryService.findByFactoryName("二号工厂")).thenReturn(null);
            when(factoryService.findByCodeIncludingDeleted("FACT002")).thenReturn(active);

            factoryMvc().perform(post("/api/factories")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(factoryBody("二号工厂", "FACT002"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value("工厂编码已存在：编码唯一，请换一个编码"));

            verify(factoryService, never()).saveFactory(any());
            verify(factoryService, never()).reviveFactory(any(), any(), any(), any());
        }

        @Test
        @DisplayName("新编码 → 正常 INSERT；并发撞键 → 业务提示不泄漏底层异常")
        void newFactoryAndConcurrentFallback() throws Exception {
            factoryMvc().perform(post("/api/factories")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(factoryBody("三号工厂", " FACT003 "))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").value("创建成功"));
            verify(factoryService).findByCodeIncludingDeleted("FACT003");
            verify(factoryService).saveFactory(any());

            doThrow(new DuplicateKeyException("Duplicate entry 'FACT001'"))
                    .when(factoryService).saveFactory(any());
            factoryMvc().perform(post("/api/factories")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(factoryBody("四号工厂", "FACT004"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value("工厂编码已存在：编码唯一，请换一个编码"));
        }
    }

    @Nested
    @DisplayName("工位")
    class Workstation {

        @Test
        @DisplayName("已删同编码 → 原位复活，不 INSERT")
        void deletedWorkstationRevived() throws Exception {
            DimWorkstation deleted = new DimWorkstation();
            deleted.setStationId(35);
            deleted.setLineId(9);
            deleted.setStationCode("CV6");
            deleted.setCameraId(12);
            deleted.setIsDeleted(1);

            when(workstationService.findByLineAndCodeIncludingDeleted(9, "CV6")).thenReturn(deleted);
            when(workstationService.reviveWorkstation(35, "CV6工位", 12)).thenReturn(true);

            workstationMvc().perform(post("/api/workstations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(workstationBody("CV6工位", "CV6"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").value("创建成功（已恢复原有工位）"));

            verify(workstationService).reviveWorkstation(eq(35), eq("CV6工位"), eq(12));
            verify(workstationService, never()).save(any());
        }

        @Test
        @DisplayName("有效同编码 → 业务提示，不 INSERT / 不复活")
        void activeWorkstationRejected() throws Exception {
            DimWorkstation active = new DimWorkstation();
            active.setStationId(36);
            active.setLineId(9);
            active.setStationCode("CV7");
            active.setIsDeleted(0);

            when(workstationService.findByLineAndCodeIncludingDeleted(9, "CV7")).thenReturn(active);

            workstationMvc().perform(post("/api/workstations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(workstationBody("CV7工位", "CV7"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value("工位编码已存在：同一产线下编码唯一，请换一个编码"));

            verify(workstationService, never()).save(any());
            verify(workstationService, never()).reviveWorkstation(any(), any(), any());
        }

        @Test
        @DisplayName("新编码 → 正常 INSERT；缺字段 → 参数提示不打库；并发撞键 → 业务提示")
        void newWorkstationAndGuards() throws Exception {
            workstationMvc().perform(post("/api/workstations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(workstationBody("CV8工位", " CV8 "))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").value("创建成功"));
            verify(workstationService).findByLineAndCodeIncludingDeleted(9, "CV8");
            verify(workstationService).save(any());

            Map<String, Object> bad = new HashMap<>();
            bad.put("stationName", "CV9");
            workstationMvc().perform(post("/api/workstations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(bad)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value("所属产线与工位编码不能为空"));

            doThrow(new DuplicateKeyException("Duplicate entry '9-CV6'"))
                    .when(workstationService).save(any());
            workstationMvc().perform(post("/api/workstations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(om.writeValueAsString(workstationBody("CV10工位", "CV10"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value("工位编码已存在：同一产线下编码唯一，请换一个编码"));
        }
    }
}
