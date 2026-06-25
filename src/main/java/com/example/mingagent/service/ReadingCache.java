package com.example.mingagent.service;

import com.example.mingagent.config.MingAgentProperties;
import com.example.mingagent.model.ReadingRequest;
import com.example.mingagent.model.ReadingResponse;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 命盘解读结果的本地持久化缓存。
 *
 * <p>采用 LRU（最近最少使用）淘汰策略 + TTL（存活时长）过期策略，
 * 并将全部条目持久化到磁盘文件，服务重启后可恢复未过期条目，
 * 避免相同请求重复调用 DeepSeek API。</p>
 *
 * <p>线程安全实现：内部使用 {@link ReentrantLock} 保护 {@link LinkedHashMap} 的访问，
 * 因为 LRU 淘汰需要在每次访问/写入时触发结构变更。</p>
 *
 * <p>持久化策略：
 * <ul>
 *   <li>启动时（{@link #load()}）从 {@code {cacheDir}/reading-cache.json} 加载条目，过滤已过期</li>
 *   <li>写入时（{@link #put}）同步全量落盘（条目数 ≤ {@link #maxSize}，性能可接受）</li>
 *   <li>命中时（{@link #get}）只更新内存 LRU 顺序，不落盘，减少 IO</li>
 *   <li>关闭时（{@link #flush()}）落盘一次，确保数据不丢</li>
 * </ul>
 * </p>
 */
@Component
public class ReadingCache {

    /** 业务日志器 */
    private static final Logger log = LoggerFactory.getLogger(ReadingCache.class);

    /** 持久化文件名（位于 cacheDir 下） */
    private static final String CACHE_FILE_NAME = "reading-cache.json";

    /** LRU 底层存储，accessOrder=true 表示访问后会将节点移动到链表尾部 */
    private final LinkedHashMap<ReadingRequest, Entry> store;

    /** 缓存最大条目数，超过后自动淘汰最久未访问的条目 */
    private final int maxSize;

    /** 缓存条目存活时长，超过则视为过期 */
    private final Duration ttl;

    /** 缓存持久化目录 */
    private final Path cacheDir;

    /** 缓存持久化文件 */
    private final Path cacheFile;

    /** 用于持久化序列化的 ObjectMapper（独立配置，避免影响主 ObjectMapper） */
    private final ObjectMapper persistMapper;

    /** 保护 store 并发访问的独占锁 */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * 构造缓存实例。
     *
     * @param properties ming-agent 业务配置（读取 cacheMaxSize / cacheDir / cacheTtl）
     */
    public ReadingCache(MingAgentProperties properties) {
        int configuredSize = properties.cacheMaxSize() == null ? 100 : properties.cacheMaxSize();
        if (configuredSize <= 0) {
            throw new IllegalArgumentException("ming.agent.cache-max-size 必须大于 0，实际值: " + configuredSize);
        }
        Duration configuredTtl = properties.cacheTtl() == null ? Duration.ofDays(30) : properties.cacheTtl();
        if (configuredTtl.isZero() || configuredTtl.isNegative()) {
            throw new IllegalArgumentException("ming.agent.cache-ttl 必须为正时长，实际值: " + configuredTtl);
        }
        String configuredDir = properties.cacheDir() == null || properties.cacheDir().isBlank()
                ? ".cache" : properties.cacheDir();
        this.maxSize = configuredSize;
        this.ttl = configuredTtl;
        this.cacheDir = Path.of(configuredDir);
        this.cacheFile = cacheDir.resolve(CACHE_FILE_NAME);
        this.store = new LinkedHashMap<>(16, 0.75f, true);
        this.persistMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    }

    /**
     * 启动时加载磁盘缓存，过滤已过期条目。
     *
     * <p>文件不存在视为空缓存；文件损坏则记录 WARN 并重置为空缓存（不抛异常，避免阻断启动）。</p>
     */
    @PostConstruct
    public void load() {
        lock.lock();
        try {
            Files.createDirectories(cacheDir);
            if (!Files.exists(cacheFile)) {
                log.info("缓存文件不存在，初始化空缓存: {}", cacheFile);
                return;
            }
            try {
                String content = Files.readString(cacheFile, StandardCharsets.UTF_8);
                PersistedData data = persistMapper.readValue(content, PersistedData.class);
                Instant now = Instant.now();
                int kept = 0;
                int expired = 0;
                if (data != null && data.entries() != null) {
                    for (CacheEntry e : data.entries()) {
                        if (Duration.between(e.createdAt(), now).compareTo(ttl) >= 0) {
                            expired++;
                            continue;
                        }
                        store.put(e.key(), new Entry(e.value(), e.createdAt()));
                        kept++;
                    }
                }
                log.info("缓存加载完成: 保留 {} 条，过滤 {} 条过期，文件={}", kept, expired, cacheFile);
            } catch (IOException e) {
                log.warn("缓存文件解析失败，重置为空缓存: {} ({})", cacheFile, e.getMessage());
                backupCorruptFile();
            }
        } catch (IOException e) {
            log.warn("缓存目录创建失败，将以纯内存模式运行: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /**
     * 服务关闭时落盘一次，确保最新内存状态写入磁盘。
     */
    @PreDestroy
    public void flush() {
        lock.lock();
        try {
            persistInternal();
            log.info("缓存已落盘关闭，当前条目数={}", store.size());
        } finally {
            lock.unlock();
        }
    }

    /**
     * 查询缓存。
     *
     * @param key 请求对象（{@link ReadingRequest} 是 record，自带 equals/hashCode）
     * @return 未命中或已过期返回 {@code null}；命中返回 {@link ReadingResponse}
     */
    public ReadingResponse get(ReadingRequest key) {
        lock.lock();
        try {
            Entry e = store.get(key);
            if (e == null) {
                return null;
            }
            if (Duration.between(e.createdAt(), Instant.now()).compareTo(ttl) >= 0) {
                log.info("缓存条目已过期，移除并回源");
                store.remove(key);
                persistInternal();
                return null;
            }
            return e.value;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 写入缓存。若写入后条目数超过 {@link #maxSize}，自动淘汰最久未访问的条目（链表头）。
     * 同步全量落盘。
     *
     * @param key   请求对象
     * @param value 解读结果（不允许为 null，避免缓存“失败结果”）
     */
    public void put(ReadingRequest key, ReadingResponse value) {
        if (key == null || value == null) {
            return;
        }
        lock.lock();
        try {
            store.put(key, new Entry(value, Instant.now()));
            if (store.size() > maxSize) {
                Map.Entry<ReadingRequest, Entry> eldest = store.entrySet().iterator().next();
                store.remove(eldest.getKey());
            }
            persistInternal();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 返回当前缓存条目数（主要用于日志/监控）。
     *
     * @return 当前缓存大小
     */
    public int size() {
        lock.lock();
        try {
            return store.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 全量序列化内存缓存到 {@link #cacheFile}。
     *
     * <p>采用“写临时文件 + 原子重命名”策略，避免写入过程中崩溃导致文件损坏。</p>
     *
     * @throws IOException 落盘失败时记录 ERROR 日志（不向上抛出，避免影响主流程）
     */
    private void persistInternal() {
        try {
            List<CacheEntry> entries = new ArrayList<>(store.size());
            for (Map.Entry<ReadingRequest, Entry> e : store.entrySet()) {
                entries.add(new CacheEntry(e.getKey(), e.getValue().value, e.getValue().createdAt));
            }
            PersistedData data = new PersistedData(entries);
            String json = persistMapper.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Path tmp = cacheFile.resolveSibling(CACHE_FILE_NAME + ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.error("缓存落盘失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 将损坏的缓存文件重命名为 .corrupt 备份，便于事后排查。
     */
    private void backupCorruptFile() {
        try {
            Path backup = cacheFile.resolveSibling(CACHE_FILE_NAME + ".corrupt");
            Files.move(cacheFile, backup, StandardCopyOption.REPLACE_EXISTING);
            log.warn("已备份损坏缓存文件到: {}", backup);
        } catch (IOException ex) {
            log.warn("备份损坏缓存文件失败: {}", ex.getMessage());
        }
    }

    /** 内存条目：值 + 创建时间（创建时间用于 TTL 判断） */
    private record Entry(ReadingResponse value, Instant createdAt) {
    }

    /** 持久化条目：键 + 值 + 创建时间 */
    private record CacheEntry(ReadingRequest key, ReadingResponse value, Instant createdAt) {
    }

    /** 持久化文件顶层结构 */
    private record PersistedData(List<CacheEntry> entries) {
    }
}
