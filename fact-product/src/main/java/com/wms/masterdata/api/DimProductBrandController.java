package com.wms.masterdata.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wms.masterdata.app.IDimProductBrandService;
import com.wms.masterdata.domain.model.DimProductBrand;
import com.wms.masterdata.infra.repository.MasterDataRepository;
import com.wms.shared.common.ResultVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 产品品牌维度表 API。
 *
 * <p>★ 2026-12-11 补齐：本 Controller 此前是空壳（只有类级路径、无任何方法），
 * 前端 BrandList.vue 的增删改全部 404。现按真实的 3 字段表
 * （brand_id / brand_code / brand_name）补齐 CRUD；品牌为物理删除（表无 is_deleted），
 * 删除前检查事实表引用，避免历史检测记录 brand_id 悬空。
 *
 * <p>鉴权：GET 落 SecurityConfig authenticated()；写操作落 ADMIN 段
 * （{@code /api/dim-product-brand/**} 的 POST/PUT/DELETE 已在白名单规则中配置）+ @PreAuthorize 双保险。
 */
@RestController
@RequestMapping("/dim-product-brand")
public class DimProductBrandController {

    @Autowired
    private IDimProductBrandService brandService;

    @Autowired
    private MasterDataRepository masterDataRepository;

    /** 品牌列表（前端管理页与下拉共用；只读接口 StatsController.getBrands 亦可） */
    @GetMapping
    public ResultVO<List<DimProductBrand>> list() {
        LambdaQueryWrapper<DimProductBrand> wrapper = new LambdaQueryWrapper<>();
        wrapper.orderByAsc(DimProductBrand::getBrandCode);
        return ResultVO.success(brandService.list(wrapper));
    }

    @GetMapping("/{id}")
    public ResultVO<DimProductBrand> getById(@PathVariable Integer id) {
        return ResultVO.success(brandService.getById(id));
    }

    /** 新增品牌（编码唯一） */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping
    public ResultVO<String> create(@RequestBody DimProductBrand brand) {
        if (brand.getBrandName() == null || brand.getBrandName().trim().isEmpty()) {
            return ResultVO.error("品牌名称不能为空");
        }
        if (brand.getBrandCode() == null || brand.getBrandCode().trim().isEmpty()) {
            return ResultVO.error("品牌编码不能为空");
        }
        brand.setBrandCode(brand.getBrandCode().trim());
        brand.setBrandName(brand.getBrandName().trim());
        try {
            brandService.save(brand);
        } catch (DuplicateKeyException e) {
            return ResultVO.error("品牌编码已存在：" + brand.getBrandCode() + "，请换一个编码");
        }
        return ResultVO.success("创建成功");
    }

    /** 编辑品牌（编码唯一，排除自身） */
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}")
    public ResultVO<String> update(@PathVariable Integer id, @RequestBody DimProductBrand brand) {
        DimProductBrand existing = brandService.getById(id);
        if (existing == null) {
            return ResultVO.fail("品牌不存在");
        }
        if (brand.getBrandName() == null || brand.getBrandName().trim().isEmpty()) {
            return ResultVO.error("品牌名称不能为空");
        }
        if (brand.getBrandCode() == null || brand.getBrandCode().trim().isEmpty()) {
            return ResultVO.error("品牌编码不能为空");
        }
        brand.setBrandCode(brand.getBrandCode().trim());
        brand.setBrandName(brand.getBrandName().trim());
        LambdaQueryWrapper<DimProductBrand> dup = new LambdaQueryWrapper<>();
        dup.eq(DimProductBrand::getBrandCode, brand.getBrandCode()).ne(DimProductBrand::getBrandId, id);
        if (brandService.count(dup) > 0) {
            return ResultVO.error("品牌编码已存在：" + brand.getBrandCode() + "，请换一个编码");
        }
        brand.setBrandId(id);
        boolean ok = brandService.updateById(brand);
        return ok ? ResultVO.success("更新成功") : ResultVO.fail("更新失败");
    }

    /** 删除品牌（被事实表引用时拒绝，防 brand_id 悬空） */
    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    public ResultVO<String> delete(@PathVariable Integer id) {
        DimProductBrand existing = brandService.getById(id);
        if (existing == null) {
            return ResultVO.fail("品牌不存在");
        }
        int used = masterDataRepository.countUsageByBrand(id);
        if (used > 0) {
            return ResultVO.fail("品牌已被 " + used + " 条检测/产量记录引用，不能删除");
        }
        brandService.removeById(id);
        return ResultVO.success("删除成功");
    }
}
