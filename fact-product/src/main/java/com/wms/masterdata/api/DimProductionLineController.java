package com.wms.masterdata.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wms.masterdata.domain.model.DimProductionLine;
import com.wms.masterdata.app.IDimProductionLineService;
import com.wms.shared.common.PageParams;
import com.wms.shared.common.ResultVO;
import org.springframework.beans.factory.annotation.Autowired;
import com.wms.masterdata.infra.repository.MasterDataRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 产线管理 API
 */
@RestController
@RequestMapping("/api/lines")
public class DimProductionLineController {

    @Autowired
    private IDimProductionLineService lineService;

    @Autowired
    private MasterDataRepository masterDataRepository;

    @GetMapping
    public ResultVO<?> listAll(@RequestParam(required = false) Integer factoryId,
                               @RequestParam(required = false) Integer page,
                               @RequestParam(required = false) Integer size,
                               @RequestParam(required = false) String keyword) {
        if (page != null || size != null) {
            int pageNo = page == null ? 1 : page;
            int pageSize = size == null ? 10 : size;
            LambdaQueryWrapper<DimProductionLine> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(factoryId != null, DimProductionLine::getFactoryId, factoryId);
            if (keyword != null && !keyword.trim().isEmpty()) {
                wrapper.and(w -> w.like(DimProductionLine::getLineName, keyword).or().like(DimProductionLine::getLineCode, keyword));
            }
            wrapper.orderByDesc(DimProductionLine::getUpdateTime).orderByDesc(DimProductionLine::getCreateTime);
            // ★ 2026-11-18 评审 M-02：分页参数归一化（上限 PageParams.MAX_SIZE）
            int safePage = PageParams.normalizePage(pageNo);
            int safeSize = PageParams.normalizeSize(pageSize, 20);
            return ResultVO.success(lineService.page(new Page<>(safePage, safeSize), wrapper));
        }
        if (factoryId != null) {
            return ResultVO.success(lineService.listByFactoryId(factoryId));
        }
        return ResultVO.success(lineService.list());
    }

    @GetMapping("/{id}")
    public ResultVO<DimProductionLine> getById(@PathVariable Integer id) {
        return ResultVO.success(lineService.getById(id));
    }

    /**
     * 新增产线（同工厂编码唯一）。
     *
     * <p>★ 2026-11-30 修复：产线是<b>逻辑删除</b>，但 {@code uk_factory_line_code}
     * 不含 {@code is_deleted} —— 直接 INSERT 重建一条已删产线必然撞唯一键，
     * 全局异常处理器把它翻成「数据访问层异常」，现场误判为数据库故障。
     * 现在与相机档案的「删除后原位复活」口径对齐：查到已删同编码行就复活并更新名称/描述，
     * 查到有效行则返回可读的业务提示；并发竞态由 DB 唯一键兜底并转成同样提示。
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping
    public ResultVO<String> create(@RequestBody DimProductionLine line) {
        if (line == null || line.getFactoryId() == null
                || line.getLineCode() == null || line.getLineCode().trim().isEmpty()) {
            return ResultVO.error("所属工厂与产线编码不能为空");
        }
        if (line.getLineName() == null || line.getLineName().trim().isEmpty()) {
            return ResultVO.error("产线名称不能为空");
        }
        if (lineService.findByLineName(line.getLineName()) != null) {
            return ResultVO.error("产线名称已存在");
        }
        String code = line.getLineCode().trim();
        DimProductionLine existing = lineService.findByFactoryAndCodeIncludingDeleted(line.getFactoryId(), code);
        if (existing != null) {
            if (existing.getIsDeleted() == null || existing.getIsDeleted() == 0) {
                return ResultVO.error("产线编码已存在：同一工厂下编码唯一，请换一个编码");
            }
            line.setLineCode(code);
            if (!lineService.reviveLine(existing.getLineId(), line.getLineName(), line.getDescription())) {
                return ResultVO.fail("恢复已删除产线失败，请重试");
            }
            return ResultVO.success("创建成功（已恢复原有产线）");
        }
        line.setLineCode(code);
        try {
            lineService.saveLine(line);
        } catch (DuplicateKeyException e) {
            // 并发下两个请求都未查到旧行时，DB 唯一键是最后一道防线
            return ResultVO.error("产线编码已存在：同一工厂下编码唯一，请换一个编码");
        }
        return ResultVO.success("创建成功");
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}")
    @Transactional
    public ResultVO<String> update(@PathVariable Integer id, @RequestBody DimProductionLine line) {
        if (lineService.getById(id) == null) {
            return ResultVO.fail("产线不存在");
        }
        line.setLineId(id);
        lineService.updateLine(line);
        if (line.getFactoryId() != null) {
            masterDataRepository.syncCameraFactoryByLine(line.getFactoryId(), id);
            masterDataRepository.remapDefectMappingByLine(id);
        }
        return ResultVO.success("更新成功");
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    public ResultVO<String> delete(@PathVariable Integer id) {
        // ★ 2026-11-04 修正：dim_workstation 补了 @TableLogic 后是**逻辑删除**，
        //   但这里的依赖检查没过滤 is_deleted → 已删除的工位仍被算作依赖，
        //   导致「工位已删、产线却永远删不掉」。
        int stationCount = masterDataRepository.countStationsByLine(id);
        // ★ 2026-11-04 修正：原查 camera_status（状态快照，可能无对应行），
        //   改为查 dim_camera（相机与产线绑定的真实来源）。
        int cameraCount = masterDataRepository.countCamerasByLine(id);
        if (stationCount > 0 || cameraCount > 0) {
            return ResultVO.fail("产线存在依赖数据，禁止直接删除。请先迁移或删除下属工位/相机后再操作。",
                    "依赖明细：工位 " + stationCount + " 条，相机 " + cameraCount + " 台。");
        }
        masterDataRepository.softDeleteLine(id);
        return ResultVO.success("删除成功");
    }

    @GetMapping("/{id}/dependencies")
    public ResultVO<Map<String, Object>> dependencies(@PathVariable Integer id) {
        // ★ 2026-11-04 修正：dim_workstation 补了 @TableLogic 后是**逻辑删除**，
        //   但这里的依赖检查没过滤 is_deleted → 已删除的工位仍被算作依赖，
        //   导致「工位已删、产线却永远删不掉」。
        int stationCount = masterDataRepository.countStationsByLine(id);
        int cameraCount = masterDataRepository.countCamerasByLine(id);
        int productionCount = masterDataRepository.countProductionByLine(id);
        int defectCount = masterDataRepository.countDetectionByLine(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("stationCount", stationCount);
        data.put("cameraCount", cameraCount);
        data.put("productionCount", productionCount);
        data.put("defectCount", defectCount);
        data.put("riskLevel", (stationCount + cameraCount + productionCount + defectCount) > 0 ? "HIGH" : "LOW");
        return ResultVO.success(data);
    }

}
