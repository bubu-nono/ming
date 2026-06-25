package com.example.mingagent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * ming-agent 业务配置项集合。
 *
 * <p>对应 {@code application.properties} 中以 {@code ming.agent} 为前缀的配置。</p>
 *
 * @param skillPath      紫微斗数 skill 资源目录路径
 * @param pythonCommand  Python 解释器命令（默认 python）
 * @param pythonPath     PYTHONPATH 环境变量值，用于排盘脚本依赖查找
 * @param cacheMaxSize   本地解读结果缓存的最大条目数（LRU 淘汰策略）
 * @param cacheDir       缓存持久化目录路径，服务重启后从此目录加载未过期条目
 * @param cacheTtl       缓存条目存活时长，超过此时长的条目视为过期不予返回
 */
@ConfigurationProperties(prefix = "ming.agent")
public record MingAgentProperties(
        String skillPath,
        String pythonCommand,
        String pythonPath,
        Integer cacheMaxSize,
        String cacheDir,
        Duration cacheTtl
) {
}
