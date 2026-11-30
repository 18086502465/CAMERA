package com.wms.masterdata.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wms.masterdata.domain.model.DimProductionLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DimProductionLineMapper extends BaseMapper<DimProductionLine> {

    /**
     * 查询同工厂同编码的产线（<b>含逻辑删除</b>）。
     *
     * <p>实体上的 {@code @TableLogic} 只作用于 BaseMapper 自动生成的 SQL；
     * 这里必须手写 SQL 才能看见 {@code is_deleted=1} 的行 —— 否则重建已删产线
     * 会被 {@code uk_factory_line_code(factory_id,line_code)} 拦下，
     * 前端只看到「数据访问层异常」。
     */
    @Select("SELECT line_id, factory_id, line_code, line_name, description, sort_order, " +
            "is_enabled, is_deleted, create_time, update_time " +
            "FROM dim_production_line WHERE factory_id = #{factoryId} AND line_code = #{lineCode} LIMIT 1")
    DimProductionLine findByFactoryAndCodeIncludingDeleted(@Param("factoryId") Integer factoryId,
                                                           @Param("lineCode") String lineCode);

    /** 逻辑删除产线原位复活（保 line_id / create_time，与相机档案复活口径一致） */
    @Update("UPDATE dim_production_line SET line_name = #{lineName}, description = #{description}, " +
            "is_deleted = 0, is_enabled = 1 WHERE line_id = #{lineId} AND is_deleted = 1")
    int reviveLine(@Param("lineId") Integer lineId, @Param("lineName") String lineName,
                   @Param("description") String description);
}
