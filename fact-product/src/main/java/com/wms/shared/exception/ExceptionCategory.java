package com.wms.shared.exception;

/**
 * 异常事件分类（对应前端五个 tab）。
 *
 * <p>与 {@code sys_exception_event.category} 一一对应。<b>新增分类必须同步</b>：
 * DDL 注释（{@code 08_exception_event.sql}）、前端 tab 与类型字典、
 * 体系规范 {@code docs/平台告警体系规划与设计.md}、第一期设计稿
 * {@code docs/archive/方案-异常告警中心设计-20261208.md}。
 *
 * <p>2026-12-08 从三类扩为五类：新增 {@link #BUSINESS} 与 {@link #SECURITY}，
 * 让「数据断流 / 良品率异常」与「令牌缺失 / 越权访问」有明确归属，
 * 不再硬塞进 SERVER 或 IMAGE。列宽 {@code varchar(20)} 足够，无需改表结构。
 */
public enum ExceptionCategory {

    /** 服务器 / 运维 / 数据库（磁盘、备份、清理、任务失联、重启、授权） */
    SERVER,

    /** 相机设备（心跳离线、超温、资源超限、未建档、令牌失效） */
    CAMERA,

    /** 图片上报链路（内容解析失败、尺寸异常、文件名不匹配、失败率超阈值） */
    IMAGE,

    /** 业务与数据质量（数据断流、产量骤降、TEST 相机混入、良品率异常） */
    BUSINESS,

    /** 安全与合规（令牌缺失、匿名探测、越权访问、敏感配置变更） */
    SECURITY
}
