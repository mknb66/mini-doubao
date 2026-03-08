package com.minidoubao.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.minidoubao.entity.SysConfig;
import com.minidoubao.mapper.SysConfigMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 系统配置：从 sys_config 读取热更新配置（如初始额度、接入点 ID）
 */
@Service
@RequiredArgsConstructor
public class SysConfigService {

    private final SysConfigMapper sysConfigMapper;

    public String getValue(String configKey) {
        SysConfig c = sysConfigMapper.selectOne(
                new LambdaQueryWrapper<SysConfig>().eq(SysConfig::getConfigKey, configKey));
        return c == null ? null : c.getConfigValue();
    }

    /** 获取整数配置，不存在或非法时返回 defaultValue */
    public int getInt(String configKey, int defaultValue) {
        String v = getValue(configKey);
        if (v == null || v.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 新用户初始 Token 数 */
    public int getInitTokens() {
        return getInt("ai.init.tokens", 10000);
    }

    /** 新用户初始生图数 */
    public int getInitImages() {
        return getInt("ai.init.images", 5);
    }

    /** 启动时自动初始化配置 */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    @org.springframework.transaction.annotation.Transactional
    public void initConfigs() {
        checkAndInit("ai.init.tokens", "10000", "新用户初始Token额度");
        checkAndInit("ai.init.images", "5", "新用户初始生图额度");
    }

    private void checkAndInit(String key, String value, String remark) {
        if (getValue(key) == null) {
            SysConfig config = new SysConfig();
            config.setConfigKey(key);
            config.setConfigValue(value);
            config.setRemark(remark);
            sysConfigMapper.insert(config);
        }
    }
}
