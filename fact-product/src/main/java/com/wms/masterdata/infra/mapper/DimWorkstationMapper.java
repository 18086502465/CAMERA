package com.wms.masterdata.infra.mapper;

import com.wms.masterdata.domain.model.DimWorkstation;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * <p>
 * 工位维度表 Mapper 接口
 * </p>
 *
 * @author 45344
 * @since 2026-01-15
 */
@Mapper
public interface DimWorkstationMapper extends BaseMapper<DimWorkstation> {

    /**
     * 查询同产线同编码工位（<b>含逻辑删除</b>）。
     *
     * <p>实体 {@code @TableLogic} 只作用于 BaseMapper 自动 SQL；这里手写 SQL 才能看见
     * {@code is_deleted=1} 的行 —— 否则重建已删工位会被
     * {@code uk_line_station_code(line_id, station_code)} 拦下，翻成「数据访问层异常」。
     * 与产线 ZK19 / 工厂同构。
     */
    @Select("SELECT workstation_id, station_code, station_name, line_id, camera_id, is_enabled, is_deleted " +
            "FROM dim_workstation WHERE line_id = #{lineId} AND station_code = #{stationCode} LIMIT 1")
    DimWorkstation findByLineAndCodeIncludingDeleted(@Param("lineId") Integer lineId,
                                                     @Param("stationCode") String stationCode);

    /** 逻辑删除工位原位复活（保 workstation_id，与产线/工厂复活口径一致） */
    @Update("UPDATE dim_workstation SET station_name = #{stationName}, camera_id = #{cameraId}, " +
            "is_deleted = 0, is_enabled = 1 WHERE workstation_id = #{stationId} AND is_deleted = 1")
    int reviveWorkstation(@Param("stationId") Integer stationId, @Param("stationName") String stationName,
                          @Param("cameraId") Integer cameraId);
}
