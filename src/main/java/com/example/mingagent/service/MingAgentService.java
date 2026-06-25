package com.example.mingagent.service;

import com.example.mingagent.config.MingAgentProperties;
import com.example.mingagent.model.ReadingRequest;
import com.example.mingagent.model.ReadingResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 紫微斗数解读服务。
 *
 * <p>处理流程：
 * <ol>
 *   <li>查询本地 LRU 缓存，命中则直接返回，避免重复调用 DeepSeek API</li>
 *   <li>未命中时调用本地 Python 排盘脚本生成命盘 JSON</li>
 *   <li>调用 DeepSeek 生成结构化解读 JSON</li>
 *   <li>成功后写入缓存（失败结果不缓存）</li>
 * </ol>
 * </p>
 */
@Service
public class MingAgentService {

    /** 业务日志器 */
    private static final Logger log = LoggerFactory.getLogger(MingAgentService.class);

    /** 排盘脚本执行超时时间 */
    private static final Duration PYTHON_TIMEOUT = Duration.ofSeconds(30);

    private final ChatClient chatClient;
    private final MingAgentProperties properties;
    private final ObjectMapper objectMapper;
    /** 本地内存缓存，相同请求命中后直接返回 */
    private final ReadingCache cache;

    /**
     * 构造服务实例。
     *
     * @param chatClientBuilder Spring AI ChatClient 构造器
     * @param properties        ming-agent 业务配置
     * @param objectMapper      JSON 序列化/反序列化工具
     * @param cache             解读结果本地缓存
     */
    public MingAgentService(ChatClient.Builder chatClientBuilder,
                            MingAgentProperties properties,
                            ObjectMapper objectMapper,
                            ReadingCache cache) {
        this.chatClient = chatClientBuilder.build();
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.cache = cache;
    }

    /**
     * 处理一次解读请求。
     *
     * @param request 用户输入（含日期、时辰、性别等）
     * @return 排盘 JSON + AI 解读 JSON 封装的 {@link ReadingResponse}
     * @throws IllegalStateException 排盘失败、AI 调用失败或 JSON 解析失败时抛出
     */
    public ReadingResponse reading(ReadingRequest request) {
        log.info("收到解读请求: dateType={}, birthDate={}, hourIndex={}, gender={}, birthPlace={}",
                request.dateType(), request.birthDate(), request.hourIndex(),
                request.gender(), request.birthPlace());

        ReadingResponse cached = cache.get(request);
        if (cached != null) {
            log.info("缓存命中，直接返回缓存结果，当前缓存大小={}", cache.size());
            return cached;
        }
        log.info("缓存未命中，开始执行排盘与 AI 解读，当前缓存大小={}", cache.size());

        JsonNode chart = calculateChart(request);
        log.info("排盘完成，开始调用 DeepSeek 生成解读");

        JsonNode reading = generateReading(request, chart);
        log.info("DeepSeek 解读生成成功，写入缓存");

        ReadingResponse response = new ReadingResponse(chart, reading);
        cache.put(request, response);
        log.info("已写入缓存，当前缓存大小={}", cache.size());

        return response;
    }

    /**
     * 调用本地 Python 排盘脚本生成命盘 JSON。
     *
     * @param request 用户输入
     * @return 排盘结果 JSON 节点
     * @throws IllegalStateException 脚本超时、退出码非 0 或读取失败时抛出
     */
    private JsonNode calculateChart(ReadingRequest request) {
        Path output = null;
        try {
            output = Files.createTempFile("ming-chart-", ".json");
            Path script = skillPath().resolve("scripts").resolve("calculate_chart.py");

            List<String> command = new ArrayList<>();
            command.add(StringUtils.hasText(properties.pythonCommand()) ? properties.pythonCommand() : "python");
            command.add(script.toString());
            command.add("lunar".equals(request.dateType()) ? "--lunar" : "--solar");
            command.add(request.birthDate());
            command.add("--hour");
            command.add(String.valueOf(request.hourIndex()));
            command.add("--gender");
            command.add(request.gender());
            if ("lunar".equals(request.dateType()) && request.leapMonth()) {
                command.add("--leap");
            }
            command.add("--output");
            command.add(output.toString());

            log.debug("执行排盘脚本: {}", String.join(" ", command));

            ProcessBuilder processBuilder = new ProcessBuilder(command)
                    .directory(skillPath().toFile())
                    .redirectErrorStream(true);
            if (StringUtils.hasText(properties.pythonPath())) {
                processBuilder.environment().put("PYTHONPATH", properties.pythonPath());
            }
            Process process = processBuilder.start();

            boolean finished = process.waitFor(PYTHON_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
            String processText = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!finished) {
                process.destroyForcibly();
                throw new IllegalStateException("排盘脚本执行超时");
            }
            if (process.exitValue() != 0) {
                throw new IllegalStateException("排盘脚本失败: " + processText);
            }
            return objectMapper.readTree(Files.readString(output, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("无法读取或执行本地 skill: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("排盘脚本被中断", e);
        } finally {
            if (output != null) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * 调用 DeepSeek 生成结构化解读 JSON。
     *
     * @param request 用户输入
     * @param chart   排盘结果
     * @return AI 返回的解读 JSON 节点
     * @throws IllegalStateException AI 返回内容无法解析为 JSON 时抛出
     */
    private JsonNode generateReading(ReadingRequest request, JsonNode chart) {
        String response = chatClient.prompt()
                .system(buildSystemPrompt())
                .user(buildUserPrompt(request, chart))
                .call()
                .content();

        try {
            return objectMapper.readTree(extractJson(response));
        } catch (IOException e) {
            throw new IllegalStateException("AI 未返回有效 JSON: " + response, e);
        }
    }

    /**
     * 构造系统提示词（含 skill 资料与解读风格约束）。
     *
     * @return 系统提示词字符串
     */
    private String buildSystemPrompt() {
        return """
                你是一个紫微斗数命盘解读 agent。你必须遵守：
                1. 只输出严格 JSON，不输出 Markdown，不输出 HTML 页面，不输出代码块。
                2. 允许在 body_text 中使用纯文本；不要使用 <div>、<section>、style、script 等 HTML。
                3. 不预言死亡，不制造恐惧，不替代医疗、法律、投资或人生重大决策。
                4. 用"倾向于""更像是""需要留意"表达，不说"你一定会"。
                5. JSON 必须符合下面结构：
                {
                  "current_decadal_branch": "辰",
                  "current_decadal_display": "辰宫 · 天机 · 天梁",
                  "summary": "一句话概括",
                  "cards": [
                    {
                      "title": "命盘底色 · 先天禀赋",
                      "badge": "紫微 · 贪狼",
                      "variant": "highlight|teal|default",
                      "full": true,
                      "body_text": "纯文本正文，可以用换行，不要 HTML",
                      "keywords": ["关键词1", "关键词2"],
                      "probabilities": [{"label": "推算置信度", "pct": 70}]
                    }
                  ],
                  "hand_reading": {
                    "items": [
                      {
                        "title": "生命线",
                        "body_text": "纯文本描述",
                        "status": "match|conflict",
                        "status_text": "与命盘某信号共振",
                        "resolution": "仅 conflict 时填写"
                      }
                    ]
                  },
                  "calibration_questions": [
                    {"text": "问题文本", "hint": "补充说明"}
                  ]
                }
                至少生成 5 张 cards：命盘底色、事业、财运、感情、当前大限。
                如果没有手相信息，省略 hand_reading。
                参考资料如下：
                """ + readSkillText("SKILL.md")
                + "\n\n【解读风格】\n" + readSkillText("references/interpretation_guide.md")
                + "\n\n【星曜参考】\n" + readSkillText("references/stars_reference.md")
                + "\n\n【四化参考】\n" + readSkillText("references/four_hua_reference.md");
    }

    /**
     * 构造用户提示词（含用户输入和排盘 JSON）。
     *
     * @param request 用户输入
     * @param chart   排盘结果
     * @return 用户提示词字符串
     */
    private String buildUserPrompt(ReadingRequest request, JsonNode chart) {
        return """
                请根据下面输入和排盘 JSON 生成 reading JSON。

                用户输入：
                - 日期类型：%s
                - 出生日期：%s
                - 时辰索引：%d
                - 性别：%s
                - 出生地：%s
                - 手相描述：%s

                排盘 JSON：
                %s
                """.formatted(
                request.dateType(),
                request.birthDate(),
                request.hourIndex(),
                request.gender(),
                blankToNone(request.birthPlace()),
                blankToNone(request.palmDescription()),
                chart.toPrettyString()
        );
    }

    /**
     * 读取 skill 目录下的文本文件。
     *
     * @param relativePath 相对于 skillPath 的路径
     * @return 文件文本内容
     * @throws IllegalStateException 读取失败时抛出
     */
    private String readSkillText(String relativePath) {
        try {
            return Files.readString(skillPath().resolve(relativePath), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 skill 文件失败: " + relativePath, e);
        }
    }

    /**
     * 获取 skill 目录路径，未配置时抛异常。
     *
     * @return skill 目录 {@link Path}
     * @throws IllegalStateException 未配置 skill-path 时抛出
     */
    private Path skillPath() {
        if (!StringUtils.hasText(properties.skillPath())) {
            throw new IllegalStateException("请配置 ming.agent.skill-path");
        }
        return Path.of(properties.skillPath());
    }

    /**
     * 从可能包含 markdown 代码块的 AI 输出中提取 JSON 文本。
     *
     * @param text AI 原始输出
     * @return 纯 JSON 文本
     */
    private String extractJson(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.startsWith("```")) {
            int firstBrace = trimmed.indexOf('{');
            int lastBrace = trimmed.lastIndexOf('}');
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                return trimmed.substring(firstBrace, lastBrace + 1);
            }
        }
        return trimmed;
    }

    /**
     * 将空白字符串转换为 "未提供"。
     *
     * @param value 原始字符串
     * @return 非空白则返回原值，否则返回 "未提供"
     */
    private String blankToNone(String value) {
        return StringUtils.hasText(value) ? value : "未提供";
    }
}
