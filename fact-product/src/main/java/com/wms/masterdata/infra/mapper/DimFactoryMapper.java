package com.wms.masterdata.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wms.masterdata.domain.model.DimFactory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DimFactoryMapper extends BaseMapper<DimFactory> {

    /**
     * 查询同编码工厂（<b>含逻辑删除</b>）。
     *
     * <p>实体 {@code @TableLogic} 只作用于 BaseMapper 自动 SQL；这里手写 SQL 才能看见
     * {@code is_deleted=1} 的行 —— 否则重建已删工厂会被 {@code uk_factory_code(factory_code)}
     * 拦下，全局异常处理器翻成「数据访问层异常」。与产线 ZK19 修复同构。
     */
    @Select("SELECT factory_id, company_id, factory_name, factory_code, address, is_deleted, create_time, update_time " +
            "FROM dim_factory WHERE factory_code = #{factoryCode} LIMIT 1")
    DimFactory findByCodeIncludingDeleted(@Param("factoryCode") String factoryCode);

    /** 逻辑删除工厂原位复活（保 factory_id / create_time） */
    @Update("UPDATE dim_factory SET factory_name = #{factoryName}, company_id = #{companyId}, " +
            "address = #{address}, is_deleted = 0 WHERE factory_id = #{factoryId} AND is_deleted = 1")
    int reviveFactory(@Param("factoryId") Integer factoryId, @Param("factoryName") String factoryName,
                      @Param("companyId") Integer companyId, @Param("address") String address);
}
