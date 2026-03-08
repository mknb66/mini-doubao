package com.minidoubao.service;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.minidoubao.entity.SysUser;
import com.minidoubao.mapper.SysUserMapper;
import org.springframework.stereotype.Service;

/**
 * 用户 CRUD 与管理端操作
 */
@Service
public class SysUserService extends ServiceImpl<SysUserMapper, SysUser> {

    public void updateStatus(Long userId, int status) {
        SysUser u = getById(userId);
        if (u != null) {
            u.setStatus(status);
            updateById(u);
        }
    }

    public boolean hasEnoughBalance(Long userId, int minTokens) {
        if (userId == null || minTokens <= 0) {
            return false;
        }
        SysUser user = getById(userId);
        if (user == null || user.getTokenBalance() == null) {
            return false;
        }
        return user.getTokenBalance() >= minTokens;
    }

    /**
     * 安全扣减余额（乐观锁）
     * @param userId 用户ID
     * @param tokens 消耗的Token数
     * @return 是否扣减成功
     */
    @org.springframework.transaction.annotation.Transactional
    public boolean reduceBalance(Long userId, int tokens) {
        if (userId == null || tokens <= 0) {
            return false;
        }

        SysUser user = getById(userId);
        if (user == null || user.getTokenBalance() == null || user.getTokenBalance() < tokens) {
            return false;
        }

        user.setTokenBalance(user.getTokenBalance() - tokens);
        user.setTotalTokenSpent((user.getTotalTokenSpent() == null ? 0 : user.getTotalTokenSpent()) + tokens);
        // MyBatis-Plus 会自动根据 @Version 字段生成: SET token_balance = ..., version = version + 1 WHERE id = ... AND version = ...
        return updateById(user);
    }

    public long sumTotalTokenSpent() {
        return list().stream().mapToLong(u -> u.getTotalTokenSpent() == null ? 0 : u.getTotalTokenSpent()).sum();
    }
}
