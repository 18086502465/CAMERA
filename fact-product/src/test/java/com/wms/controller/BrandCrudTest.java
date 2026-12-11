package com.wms.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.masterdata.api.DimProductBrandController;
import com.wms.masterdata.app.IDimProductBrandService;
import com.wms.masterdata.domain.model.DimProductBrand;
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
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 品牌 CRUD 补齐的回归测试（2026-12-11）。
 *
 * <p>此前 DimProductBrandController 是空壳，前端增删改全部 404。本测试冻结：
 * 三字段校验、编码唯一（新增/编辑）、并发兜底、删除引用保护。
 */
@ExtendWith(MockitoExtension.class)
class BrandCrudTest {

    private final ObjectMapper om = new ObjectMapper();

    @Mock
    private IDimProductBrandService brandService;
    @Mock
    private MasterDataRepository masterDataRepository;
    @InjectMocks
    private DimProductBrandController controller;

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private Map<String, Object> body(String name, String code) {
        Map<String, Object> m = new HashMap<>();
        m.put("brandName", name);
        m.put("brandCode", code);
        return m;
    }

    @Test
    @DisplayName("新增：正常保存，编码/名称去空格")
    void createOk() throws Exception {
        mvc().perform(post("/dim-product-brand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("  亲宝宝  ", "  QBB  "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("创建成功"));
        verify(brandService).save(argThat(b -> "QBB".equals(b.getBrandCode())
                && "亲宝宝".equals(b.getBrandName())));
    }

    @Test
    @DisplayName("新增：并发撞唯一键 → 业务提示，不泄漏底层异常")
    void createDuplicateKey() throws Exception {
        doThrow(new DuplicateKeyException("Duplicate entry 'QBB'"))
                .when(brandService).save(any());
        mvc().perform(post("/dim-product-brand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("亲宝宝", "QBB"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("品牌编码已存在：QBB，请换一个编码"));
    }

    @Test
    @DisplayName("编辑：编码重复（其它品牌占用）→ 拒绝")
    void updateCodeConflict() throws Exception {
        DimProductBrand existing = new DimProductBrand();
        existing.setBrandId(1);
        existing.setBrandCode("QBB");
        when(brandService.getById(1)).thenReturn(existing);
        when(brandService.count(any())).thenReturn(1L);

        mvc().perform(put("/dim-product-brand/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("新名", "SZWG"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("品牌编码已存在：SZWG，请换一个编码"));
        verify(brandService, never()).updateById(any());
    }

    @Test
    @DisplayName("删除：被检测记录引用 → 拒绝")
    void deleteReferenced() throws Exception {
        DimProductBrand existing = new DimProductBrand();
        existing.setBrandId(2);
        when(brandService.getById(2)).thenReturn(existing);
        when(masterDataRepository.countUsageByBrand(2)).thenReturn(37);

        mvc().perform(delete("/dim-product-brand/2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("品牌已被 37 条检测/产量记录引用，不能删除"));
        verify(brandService, never()).removeById(any());
    }

    @Test
    @DisplayName("删除：无引用 → 成功")
    void deleteOk() throws Exception {
        DimProductBrand existing = new DimProductBrand();
        existing.setBrandId(3);
        when(brandService.getById(3)).thenReturn(existing);
        when(masterDataRepository.countUsageByBrand(3)).thenReturn(0);

        mvc().perform(delete("/dim-product-brand/3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("删除成功"));
        verify(brandService).removeById(3);
    }

    @Test
    @DisplayName("缺字段 → 参数提示，不打数据库")
    void missingFields() throws Exception {
        mvc().perform(post("/dim-product-brand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(body("", "QBB"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("品牌名称不能为空"));
        verify(brandService, never()).save(any());
    }
}
