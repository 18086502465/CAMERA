package com.wms.masterdata.app;

import com.baomidou.mybatisplus.extension.service.IService;
import com.wms.masterdata.domain.model.DimProductionLine;
import java.util.List;

public interface IDimProductionLineService extends IService<DimProductionLine> {
    List<DimProductionLine> listByFactoryId(Integer factoryId);
    DimProductionLine findByLineName(String lineName);
    /** 含逻辑删除的同工厂同编码产线（新增时判重用） */
    DimProductionLine findByFactoryAndCodeIncludingDeleted(Integer factoryId, String lineCode);
    /** 逻辑删除产线原位复活 */
    boolean reviveLine(Integer lineId, String lineName, String description);
    boolean saveLine(DimProductionLine line);
    boolean updateLine(DimProductionLine line);
    boolean deleteLine(Integer lineId);
    List<DimProductionLine> listByFactoryIds(List<Integer> factoryIds);
}
