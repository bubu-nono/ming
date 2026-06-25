# 基础镜像：Debian + Java 25 + Python 3.11
FROM eclipse-temurin:25-jdk-jammy

# 安装 Python 3.11 和依赖
RUN apt-get update && apt-get install -y --no-install-recommends \
    python3.11 \
    python3-pip \
    python3-setuptools \
    python3-wheel \
    && rm -rf /var/lib/apt/lists/*

# 设置 Python 环境
RUN update-alternatives --install /usr/bin/python3 python3 /usr/bin/python3.11 1
RUN python3 -m pip install --upgrade pip

# 工作目录
WORKDIR /app

# 复制 Java 应用
COPY target/ming-agent-0.0.1-SNAPSHOT.jar app.jar

# 复制 skill 资料（mingli-master）
COPY mingli-master/ mingli-master/

# 安装 Python 依赖（根据 mingli-master 需求）
RUN if [ -f mingli-master/requirements.txt ]; then pip install -r mingli-master/requirements.txt; fi

# 暴露端口
EXPOSE 8080

# 启动命令（Cloud Run 要求监听 $PORT 环境变量）
CMD ["java", "-jar", "app.jar", "--server.port=${PORT:8080}"]
