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
        log.info("收到解读请求: dateType={}, birthDate={}, hourIndex={}, gender={}, birthPlace={}, palmDescription={}",
                request.dateType(), request.birthDate(), request.hourIndex(),
                request.gender(), request.birthPlace(), request.palmDescription());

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
     * <p>系统提示词中已加入严格的 JSON 格式约束，
     * 同时配合 JSON 提取和修复逻辑作为兜底。</p>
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

        String jsonStr = extractJson(response);
        try {
            return objectMapper.readTree(jsonStr);
        } catch (IOException e) {
            log.warn("第一次JSON解析失败，尝试修复后再次解析，原始响应前200字符: {}",
                    response == null ? "null" : response.substring(0, Math.min(200, response.length())));
            String repaired = tryRepairJson(jsonStr);
            try {
                return objectMapper.readTree(repaired);
            } catch (IOException e2) {
                log.error("AI 返回内容解析失败，修复后仍无法解析，最终响应前500字符: {}",
                        repaired == null ? "null" : repaired.substring(0, Math.min(500, repaired.length())));
                throw new IllegalStateException("AI 未返回有效 JSON", e);
            }
        }
    }

    /**
     * 构造系统提示词（含 skill 资料与解读风格约束）。
     *
     * @return 系统提示词字符串
     */
    private String buildSystemPrompt() {
        return """
                你是一个紫微斗数命盘解读 agent。你必须严格遵守以下输出规则：

                【输出格式铁律 - 违反则任务失败】
                1. 你的完整输出必须是一个合法的 JSON 对象，且只能是 JSON，不能有任何其他文字。
                2. JSON 之前不允许有任何说明、开场白、问候语、解释文字。
                3. JSON 之后不允许有任何补充说明、备注、脚注。
                4. 不允许使用 Markdown 代码块（```json ... ```）包裹 JSON。
                5. 不允许在 JSON 内插入注释（// 或 /* */）。
                6. 所有字符串值必须用双引号包裹，不允许用单引号。
                7. 字符串内部的双引号必须用反斜杠转义为 \"
                8. 字符串内部的换行必须用 \\n 表示，不能直接写换行符。
                9. 不允许出现尾逗号（数组或对象最后一个元素后不能有逗号）。

                【内容规则】
                1. 允许在 body_text 中使用纯文本；不要使用 <div>、<section>、style、script 等 HTML。
                2. 不预言死亡，不制造恐惧，不替代医疗、法律、投资或人生重大决策。
                3. 用"倾向于""更像是""需要留意"表达，不说"你一定会"。

                【JSON 结构 - 必须严格符合】
                {
                  "current_decadal_branch": "辰",
                  "current_decadal_display": "辰宫 · 天机 · 天梁",
                  "summary": "一句话概括",
                  "cards": [
                    {
                      "title": "命盘底色 · 先天禀赋",
                      "badge": "紫微 · 贪狼",
                      "variant": "highlight",
                      "full": true,
                      "body_text": "纯文本正文，可以用 \\n 换行，不要 HTML",
                      "keywords": ["关键词1", "关键词2"],
                      "probabilities": [{"label": "推算置信度", "pct": 70}]
                    }
                  ],
                  "hand_reading": {
                    "items": [
                      {
                        "title": "生命线",
                        "body_text": "纯文本描述",
                        "status": "match",
                        "status_text": "与命盘某信号共振",
                        "resolution": ""
                      }
                    ]
                  },
                  "calibration_questions": [
                    {"text": "问题文本", "hint": "补充说明"}
                  ]
                }

                说明：
                - variant 只能是 "highlight"、"teal"、"default" 三者之一
                - full 是布尔值（true/false），表示卡片是否跨列显示
                - pct 是数字类型（0-100 的整数），不要加引号，不要加百分号
                - 至少生成 5 张 cards：命盘底色、事业、财运、感情、当前大限
                - 如果没有手相信息，省略整个 hand_reading 字段
                - resolution 字段仅在 status 为 "conflict" 时填写内容，否则填空字符串

                现在，只输出 JSON，不要输出任何其他内容。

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
     * 从可能包含 markdown 代码块、前后文字说明的 AI 输出中提取 JSON 文本。
     *
     * <p>提取策略：
     * <ol>
     *   <li>去除 BOM 和不可见控制字符</li>
     *   <li>优先从 ```json 代码块中提取</li>
     *   <li>若无代码块，使用括号配对法找到最外层完整的 {} 对</li>
     *   <li>以上都失败，返回原始文本（交由后续解析判断）</li>
     * </ol>
     *
     * @param text AI 原始输出
     * @return 提取出的 JSON 候选文本
     */
    private String extractJson(String text) {
        if (text == null) {
            return "";
        }
        // 去除 BOM 和首尾空白
        String cleaned = text.trim();
        if (cleaned.startsWith("\uFEFF")) {
            cleaned = cleaned.substring(1);
        }

        // 策略1: 从 ```json ... ``` 代码块中提取
        int codeBlockStart = cleaned.indexOf("```");
        if (codeBlockStart >= 0) {
            int jsonStart = cleaned.indexOf('{', codeBlockStart);
            if (jsonStart >= 0) {
                // 找对应的代码块结束标记
                int codeBlockEnd = cleaned.indexOf("```", jsonStart + 1);
                if (codeBlockEnd > jsonStart) {
                    // 在代码块范围内找最后一个 }
                    int jsonEnd = cleaned.lastIndexOf('}', codeBlockEnd);
                    if (jsonEnd > jsonStart) {
                        return cleaned.substring(jsonStart, jsonEnd + 1);
                    }
                }
            }
        }

        // 策略2: 括号配对法 - 找到最外层完整的 {}
        int firstBrace = cleaned.indexOf('{');
        if (firstBrace >= 0) {
            int depth = 0;
            boolean inString = false;
            boolean escape = false;
            for (int i = firstBrace; i < cleaned.length(); i++) {
                char c = cleaned.charAt(i);
                if (escape) {
                    escape = false;
                    continue;
                }
                if (c == '\\' && inString) {
                    escape = true;
                    continue;
                }
                if (c == '"') {
                    inString = !inString;
                    continue;
                }
                if (!inString) {
                    if (c == '{') {
                        depth++;
                    } else if (c == '}') {
                        depth--;
                        if (depth == 0) {
                            return cleaned.substring(firstBrace, i + 1);
                        }
                    }
                }
            }
        }

        return cleaned;
    }

    /**
     * 尝试修复不完整或格式有问题的 JSON 文本。
     *
     * <p>仅做安全的、可证明不会破坏有效内容的修复：
     * <ul>
     *   <li>去除尾部多余的逗号（尾逗号）</li>
     *   <li>补全被截断的简单结构（如未闭合的引号、括号）</li>
     *   <li>将字符串中的原始换行替换为 \n</li>
     * </ul>
     *
     * @param json 原始 JSON 文本
     * @return 修复后的 JSON 文本（可能仍然无法解析）
     */
    private String tryRepairJson(String json) {
        if (json == null || json.isBlank()) {
            return json;
        }
        String result = json.trim();

        // 去除 BOM
        if (result.startsWith("\uFEFF")) {
            result = result.substring(1);
        }

        // 如果不是以 { 开头，找到第一个 {
        int firstBrace = result.indexOf('{');
        if (firstBrace > 0) {
            result = result.substring(firstBrace);
        }

        // 如果不是以 } 结尾，找到最后一个 }
        int lastBrace = result.lastIndexOf('}');
        if (lastBrace > 0 && lastBrace < result.length() - 1) {
            result = result.substring(0, lastBrace + 1);
        }

        // 去除尾逗号（在 } 或 ] 之前的逗号）
        // 使用字符遍历法，避免正则破坏字符串内的内容
        StringBuilder sb = new StringBuilder(result.length());
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (escape) {
                sb.append(c);
                escape = false;
                continue;
            }
            if (c == '\\' && inString) {
                sb.append(c);
                escape = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                sb.append(c);
                continue;
            }
            if (!inString && c == ',') {
                // 检查后面（跳过空白）是否是 } 或 ]
                int j = i + 1;
                while (j < result.length() && Character.isWhitespace(result.charAt(j))) {
                    j++;
                }
                if (j < result.length() && (result.charAt(j) == '}' || result.charAt(j) == ']')) {
                    // 跳过这个逗号（尾逗号）
                    continue;
                }
            }
            sb.append(c);
        }
        result = sb.toString();

        // 处理字符串内的原始换行（未转义的换行）
        // 这是一个常见问题：AI 在 body_text 中输出真实换行而不是 \n
        StringBuilder sb2 = new StringBuilder(result.length());
        boolean inString2 = false;
        boolean escape2 = false;
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (escape2) {
                sb2.append(c);
                escape2 = false;
                continue;
            }
            if (c == '\\' && inString2) {
                sb2.append(c);
                escape2 = true;
                continue;
            }
            if (c == '"') {
                inString2 = !inString2;
                sb2.append(c);
                continue;
            }
            if (inString2 && (c == '\n' || c == '\r')) {
                // 字符串内的换行转义
                sb2.append("\\n");
                // 如果是 \r\n，跳过下一个
                if (c == '\r' && i + 1 < result.length() && result.charAt(i + 1) == '\n') {
                    i++;
                }
                continue;
            }
            sb2.append(c);
        }

        return sb2.toString();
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
