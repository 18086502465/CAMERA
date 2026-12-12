package com.wms.masterdata.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wms.masterdata.domain.model.DimFactory;
import com.wms.masterdata.app.IDimFactoryService;
import com.wms.shared.common.PageParams;
import com.wms.shared.common.ResultVO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.dao.DuplicateKeyException;
import com.wms.masterdata.infra.repository.MasterDataRepository;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 工厂管理 API
 */
@RestController
@RequestMapping("/api/factories")
public class DimFactoryController {

    @Autowired
    private IDimFactoryService factoryService;

    @Autowired
    private MasterDataRepository masterDataRepository;

    @GetMapping
    public ResultVO<?> listAll(@RequestParam(required = false) Integer companyId,
                               @RequestParam(required = false) Integer page,
                               @RequestParam(required = false) Integer size,
                               @RequestParam(required = false) String keyword) {
        if (page != null || size != null) {
            int pageNo = page == null ? 1 : page;
            int pageSize = size == null ? 10 : size;
            LambdaQueryWrapper<DimFactory> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(companyId != null, DimFactory::getCompanyId, companyId);
            if (keyword != null && !keyword.trim().isEmpty()) {
                wrapper.and(w -> w.like(DimFactory::getFactoryName, keyword).or().like(DimFactory::getFactoryCode, keyword));
            }
            wrapper.orderByDesc(DimFactory::getUpdateTime).orderByDesc(DimFactory::getCreateTime);
            // ★ 2026-11-18 评审 M-02：分页参数归一化（上限 PageParams.MAX_SIZE）
            int safePage = PageParams.normalizePage(pageNo);
            int safeSize = PageParams.normalizeSize(pageSize, 20);
            return ResultVO.success(factoryService.page(new Page<>(safePage, safeSize), wrapper));
        }
        if (companyId != null) {
            return ResultVO.success(factoryService.listByCompanyId(companyId));
        }
        return ResultVO.success(factoryService.list());
    }

    @GetMapping("/{id}")
    public ResultVO<DimFactory> getById(@PathVariable Integer id) {
        return ResultVO.success(factoryService.getById(id));
    }

    /**
     * 注册页专用：<b>匿名可读</b>的工厂精简列表（仅 id / 编码 / 名称）。
     *
     * <p>★ 2026-12-12 修复「注册页打不开」：{@code Register.vue} 挂载时要拉工厂下拉
     * （「所属工厂」是必填项），原先调的是 {@code GET /api/factories?size=100} ——
     * 该路径需要登录，未登录必 401；而前端响应拦截器对 401 的处置是
     * 「清 token + 跳登录页并提示登录状态已失效」，于是**直连 /register 一律被弹回 /login**，
     * 注册功能整体不可用（验收记录 P1-1，实测截图即登录页 + 401 /api/factories）。
     *
     * <p>为什么不直接把 {@code /api/factories} 放行：那是管理端完整列表，
     * 带地址、公司、时间等字段且支持分页搜索，暴露面不必要地大。
     * 这里单独给一个只读、只有三个展示字段的端点，另在 SecurityConfig 单独放行。
     *
     * <p>返回 {@code List} 而非分页对象：注册下拉是一次性全量，
     * 前端不必再处理 records 结构；工厂数量是量级 10 的主数据，没有性能顾虑。
     */
    @GetMapping("/public-options")
    public ResultVO<?> publicOptions() {
        // @TableLogic 自动过滤 is_deleted=1，无需手工判删
        java.util.List<DimFactory> list = factoryService.list(
                new LambdaQueryWrapper<DimFactory>().orderByAsc(DimFactory::getFactoryId));
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>(list.size());
        for (DimFactory f : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("factoryId", f.getFactoryId());
            m.put("factoryCode", f.getFactoryCode());
            m.put("factoryName", f.getFactoryName());
            out.add(m);
        }
        return ResultVO.success(out);
    }

    /**
     * 新增工厂（编码唯一）。
     *
     * <p>★ 2026-12-11 修复：工厂是<b>逻辑删除</b>，但 {@code uk_factory_code(factory_code)}
     * 不含 {@code is_deleted} —— 重建已删工厂必然撞唯一键，全局异常处理器翻成「数据访问层异常」。
     * 与产线 ZK19 / 工位同构，改为「已删原位复活 / 有效重复业务提示 / 新编码 INSERT」三档。
     */
    @PostMapping
    public ResultVO<String> create(@RequestBody DimFactory factory) {
        if (factory.getFactoryName() == null || factory.getFactoryName().trim().isEmpty()) {
            return ResultVO.error("工厂名称不能为空");
        }
        if (factory.getFactoryCode() == null || factory.getFactoryCode().trim().isEmpty()) {
            return ResultVO.error("工厂编码不能为空");
        }
        // 名称重复（有效行）先挡一道，保持原有提示口径
        if (factoryService.findByFactoryName(factory.getFactoryName().trim()) != null) {
            return ResultVO.error("工厂名称已存在");
        }
        String code = factory.getFactoryCode().trim();
        DimFactory existing = factoryService.findByCodeIncludingDeleted(code);
        if (existing != null) {
            if (existing.getIsDeleted() == null || existing.getIsDeleted() == 0) {
                return ResultVO.error("工厂编码已存在：编码唯一，请换一个编码");
            }
            factory.setFactoryCode(code);
            Integer companyId = factory.getCompanyId() == null ? existing.getCompanyId() : factory.getCompanyId();
            if (!factoryService.reviveFactory(existing.getFactoryId(), factory.getFactoryName().trim(),
                    companyId, factory.getAddress())) {
                return ResultVO.fail("恢复已删除工厂失败，请重试");
            }
            return ResultVO.success("创建成功（已恢复原有工厂）");
        }
        factory.setFactoryCode(code);
        try {
            factoryService.saveFactory(factory);
        } catch (DuplicateKeyException e) {
            // 并发下两请求都未查到旧行时，DB 唯一键兜底
            return ResultVO.error("工厂编码已存在：编码唯一，请换一个编码");
        }
        return ResultVO.success("创建成功");
    }

    @PutMapping("/{id}")
    public ResultVO<String> update(@PathVariable Integer id, @RequestBody DimFactory factory) {
        if (factoryService.getById(id) == null) {
            return ResultVO.fail("工厂不存在");
        }
        factory.setFactoryId(id);
        factoryService.updateFactory(factory);
        return ResultVO.success("更新成功");
    }

    /**
     * 删除工厂。
     *
     * <p><b>2026-11-04 修正</b>：原方法<b>缺少 {@code @PreAuthorize("hasRole('ADMIN')")}</b>，
     * 而同类的产线/工位/相机删除接口都有 —— 导致任何已登录用户都能删工厂。
     * 这是权限漏洞，本次补齐。
     */
    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    public ResultVO<String> delete(@PathVariable Integer id) {
        int lineCount = masterDataRepository.countLinesByFactory(id);
        int userCount = masterDataRepository.countUsersByFactory(id);
        if (lineCount > 0 || userCount > 0) {
            return ResultVO.fail("工厂存在依赖数据，禁止直接删除。请先迁移或删除下属产线/用户后再操作。",
                    "依赖明细：产线 " + lineCount + " 条，用户 " + userCount + " 条。");
        }
        masterDataRepository.softDeleteFactory(id);
        return ResultVO.success("删除成功");
    }

    @GetMapping("/{id}/dependencies")
    public ResultVO<Map<String, Object>> dependencies(@PathVariable Integer id) {
        int lineCount = masterDataRepository.countLinesByFactory(id);
        // ★ 2026-11-04 修正：dim_workstation 是逻辑删除，需过滤 is_deleted
        int stationCount = masterDataRepository.countStationsByFactory(id);
        // ★ 2026-11-04 修正：原查 camera_status（状态快照，可能无对应行），
        //   改为查 dim_camera（相机与产线绑定的真实来源）。
        int cameraCount = masterDataRepository.countCamerasByFactory(id);
        int userCount = masterDataRepository.countUsersByFactory(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("lineCount", lineCount);
        data.put("stationCount", stationCount);
        data.put("cameraCount", cameraCount);
        data.put("userCount", userCount);
        data.put("riskLevel", (lineCount + stationCount + cameraCount + userCount) > 0 ? "HIGH" : "LOW");
        return ResultVO.success(data);
    }

}
