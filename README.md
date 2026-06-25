# Ming Agent

Java 25 + Spring Boot + Spring AI DeepSeek 的紫微斗数 AI Agent 示例。

## 运行

```powershell
$env:DEEPSEEK_API_KEY="你的 DeepSeek API Key"
java -jar E:\work\ming\target\ming-agent-0.0.1-SNAPSHOT.jar
```

然后打开：

```text
http://localhost:8080/
```

## 接口

```http
POST /api/agent/reading
Content-Type: application/json
```

```json
{
  "dateType": "solar",
  "birthDate": "1991-8-15",
  "hourIndex": 1,
  "gender": "男",
  "leapMonth": false,
  "birthPlace": "北京",
  "palmDescription": "生命线清晰，智慧线略下弯"
}
```

后端会先调用 `E:/work/mingli-master/scripts/calculate_chart.py` 排盘，再调用 DeepSeek 生成结构化 JSON，前端只用 JSON 渲染页面。

## 本地依赖

Python 依赖安装在项目目录：

```text
E:/work/ming/.python-packages
```

对应配置在 `src/main/resources/application.properties`：

```properties
ming.agent.python-path=${PYTHONPATH:E:/work/ming/.python-packages}
```

## 解读结果缓存

为避免相同请求重复调用 DeepSeek API，服务内置本地持久化缓存，关键特性：

- **LRU 淘汰**：容量上限默认 `100` 条，超出后淘汰最久未访问的条目
- **TTL 过期**：条目存活时长默认 `30 天`，过期后命中时自动移除并回源
- **持久化**：全部条目以 JSON 形式写入 `ming.agent.cache-dir` 指定目录（默认 `E:/work/ming/.cache/reading-cache.json`），服务重启后自动加载未过期条目
- **原子写入**：落盘采用“写临时文件 + 原子重命名”，避免写入过程中崩溃导致文件损坏
- **损坏自愈**：启动时若缓存文件解析失败，自动备份为 `reading-cache.json.corrupt` 并重置为空缓存，不阻断启动
- **失败不缓存**：排盘或 AI 调用失败时不写入缓存，避免污染

### 配置项

| 配置 | 默认值 | 说明 |
|---|---|---|
| `ming.agent.cache-max-size` | `100` | 缓存最大条目数 |
| `ming.agent.cache-ttl` | `30d` | 缓存存活时长（Spring Boot Duration 格式，如 `24h`、`7d`、`P30D`） |
| `ming.agent.cache-dir` | `E:/work/ming/.cache` | 缓存持久化目录 |

### 缓存文件结构

```json
{
  "entries": [
    {
      "key":   { "dateType": "solar", "birthDate": "1991-8-15", "hourIndex": 1, "gender": "男", "leapMonth": false, "birthPlace": "北京", "palmDescription": "生命线清晰，智慧线略下弯" },
      "value": { "chart": { ... }, "reading": { ... } },
      "createdAt": "2026-06-25T05:36:45.523Z"
    }
  ]
}
```

> 注意：TTL 仅控制条目“逻辑过期”，是否真正回源取决于命中时的惰性清理。
> 若需彻底清空缓存，停止服务后删除 `cache-dir` 目录下的 `reading-cache.json` 即可。
