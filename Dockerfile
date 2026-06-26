# 第一阶段：构建 Java 项目
FROM maven:3.9-eclipse-temurin-25 AS builder

WORKDIR /build

COPY pom.xml .
COPY src/ src/

RUN mvn clean package -DskipTests

# 第二阶段：运行时环境
FROM eclipse-temurin:25-jdk-jammy

RUN apt-get update && apt-get install -y --no-install-recommends \
    python3.11 \
    python3-pip \
    python3-setuptools \
    python3-wheel \
    && rm -rf /var/lib/apt/lists/*

RUN update-alternatives --install /usr/bin/python3 python3 /usr/bin/python3.11 1
RUN python3 -m pip install --upgrade pip

WORKDIR /app

COPY --from=builder /build/target/ming-agent-0.0.1-SNAPSHOT.jar /app/app.jar

COPY mingli-master /app/mingli-master/

RUN ls -la /app/mingli-master/ && ls -la /app/mingli-master/scripts/ && ls -la /app/mingli-master/references/

RUN if [ -f /app/mingli-master/requirements.txt ]; then pip install -r /app/mingli-master/requirements.txt; fi

EXPOSE 8080

CMD ["sh", "-c", "java -jar app.jar --server.port=${PORT:-8080}"]
