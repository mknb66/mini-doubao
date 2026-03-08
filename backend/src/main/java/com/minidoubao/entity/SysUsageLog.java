package com.minidoubao.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 消耗明细表 (V9.0)，管理端统计用
 */
@Data
@TableName("sys_usage_log")
public class SysUsageLog {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String modelName;
    private Integer tokens;
    private String type;
    private LocalDateTime createTime;
}
