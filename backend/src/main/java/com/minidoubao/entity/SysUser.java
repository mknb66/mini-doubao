package com.minidoubao.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户表
 */
@Data
@TableName("sys_user")
public class SysUser {

    @TableId(type = IdType.AUTO)
    private Long id;
    /** 兼容旧字段，后续可迁移移除 */
    private String phone;
    /** 新认证主字段：邮箱 */
    private String email;
    /** BCrypt 哈希，不存明文 */
    private String password;
    private String salt;
    private String username;
    private String avatar;
    private String role;
    private Integer status;
    private Long tokenBalance;
    private Integer imageBalance;
    private Long totalTokenSpent;
    private Integer totalImageSpent;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
    /** 乐观锁版本号 */
    @com.baomidou.mybatisplus.annotation.Version
    private Integer version;
}
