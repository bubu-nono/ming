# Ming Agent

Java 25 + Spring Boot + Spring AI DeepSeek 的紫微斗数 AI Agent 示例。

## 本地运行

```powershell
$env:DEEPSEEK_API_KEY="你的 DeepSeek API Key"
java -jar target/ming-agent-0.0.1-SNAPSHOT.jar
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

后端会先调用 `mingli-master/scripts/calculate_chart.py` 排盘，再调用 DeepSeek 生成结构化 JSON，前端只用 JSON 渲染页面。

## 本地依赖

Python 依赖安装在项目目录：

```text
./.python-packages
```

## 解读结果缓存

为避免相同请求重复调用 DeepSeek API，服务内置本地持久化缓存：

- **LRU 淘汰**：容量上限默认 `100` 条
- **TTL 过期**：条目存活时长默认 `30 天`
- **持久化**：写入 `ming.agent.cache-dir` 指定目录，服务重启后自动加载未过期条目

### 配置项

| 配置 | 默认值 | 说明 |
|---|---|---|
| `ming.agent.cache-max-size` | `100` | 缓存最大条目数 |
| `ming.agent.cache-ttl` | `30d` | 缓存存活时长 |
| `ming.agent.cache-dir` | `./.cache` | 缓存持久化目录 |

---

## 部署到 Google Cloud

### 前提条件

1. 安装 [Google Cloud SDK](https://cloud.google.com/sdk/docs/install)
2. 登录：`gcloud auth login`
3. 设置项目：`gcloud config set project YOUR_PROJECT_ID`

### 步骤 1：创建 Artifact Registry 仓库

```bash
gcloud artifacts repositories create ming-agent-repo \
  --repository-format=docker \
  --location=us-central1 \
  --description="Ming Agent Docker images"
```

### 步骤 2：配置 Cloud Run 环境变量

编辑 `cloudbuild.yaml`，替换 `_DEEPSEEK_API_KEY` 为你的密钥：

```yaml
substitutions:
  _DEEPSEEK_API_KEY: 'your-deepseek-api-key'
```

### 步骤 3：执行构建与部署

```bash
gcloud builds submit --config cloudbuild.yaml .
```

### 步骤 4：验证部署

部署完成后会输出服务 URL，测试：

```bash
curl -X POST https://ming-agent-xxxx-uc.a.run.app/api/agent/reading \
  -H "Content-Type: application/json" \
  -d '{"dateType":"solar","birthDate":"1991-8-15","hourIndex":1,"gender":"男","leapMonth":false,"birthPlace":"北京","palmDescription":""}'
```

### 环境变量说明

| 环境变量 | 默认值 | 说明 |
|---|---|---|
| `DEEPSEEK_API_KEY` | （必填） | DeepSeek API Key |
| `PORT` | `8080` | Cloud Run 服务端口 |
| `MING_AGENT_SKILL_PATH` | `./mingli-master` | skill 资料目录 |
| `MING_AGENT_PYTHON_COMMAND` | `python3` | Python 解释器命令 |
| `MING_AGENT_CACHE_MAX_SIZE` | `100` | 缓存最大条目数 |
| `MING_AGENT_CACHE_TTL` | `30d` | 缓存存活时长 |
| `MING_AGENT_CACHE_DIR` | `./.cache` | 缓存持久化目录 |

### 手动构建镜像（可选）

```bash
# 构建
docker build -t ming-agent .

# 运行（本地测试）
docker run -p 8080:8080 \
  -e DEEPSEEK_API_KEY="your-api-key" \
  ming-agent

# 推送
docker tag ming-agent us-central1-docker.pkg.dev/YOUR_PROJECT_ID/ming-agent-repo/ming-agent:latest
docker push us-central1-docker.pkg.dev/YOUR_PROJECT_ID/ming-agent-repo/ming-agent:latest
```

### 注意事项

1. **Python 脚本依赖**：`mingli-master` 目录会被打包进 Docker 镜像
2. **缓存持久化**：Cloud Run 实例重启时 `.cache` 目录会丢失，如需跨实例共享缓存，考虑使用 Cloud Storage
3. **扩缩容**：设置 `--min-instances=0` 可实现零冷启动（按需付费），`--max-instances=5` 限制最大并发
4. **安全**：API Key 通过 Cloud Run 环境变量管理，不在代码中硬编码
