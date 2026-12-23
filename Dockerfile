# syntax=docker/dockerfile:1

# ============ 构建阶段：Maven 3.9 + JDK 21 打包 ============
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# 容器内 Maven 镜像加速（国内网络可用；按需修改/删除 docker/maven-settings.xml）
COPY docker/maven-settings.xml /root/.m2/settings.xml

# 先只复制 pom.xml 解析依赖，配合 BuildKit 缓存 /root/.m2/repository 复用依赖层
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -q dependency:go-offline -DskipTests || true

# 再复制源码并打包（单元测试请在本地/CI 执行：mvn test）
COPY src ./src
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B clean package -DskipTests

# ============ 运行阶段：精简 JRE 21 运行镜像 ============
FROM eclipse-temurin:21-jre
WORKDIR /app

# 时区与 UTF-8 字符集；JVM 内存/GC 参数可通过 JAVA_OPTS 覆盖
# LOG_DIR：应用日志目录（logback-spring.xml 读取，默认 /app/logs，compose 挂载到宿主机 ./logs）
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    LOG_DIR=/app/logs \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=25.0 -XX:+UseG1GC -Dfile.encoding=UTF-8"

# curl: 容器健康检查；ca-certificates: 访问 LLM HTTPS API；tzdata: 让 TZ 在容器内生效
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates tzdata \
    && rm -rf /var/lib/apt/lists/*

# 非 root 运行用户（uid/gid 10001），并准备运行目录（日志 / 本地 .uct8086 配置）
RUN groupadd --system --gid 10001 harness \
    && useradd --system --uid 10001 --gid harness --home-dir /app --shell /usr/sbin/nologin harness \
    && mkdir -p /app/logs /app/.uct8086 \
    && chown -R harness:harness /app

# 可执行 fat jar（Spring Boot Maven 插件产物）
COPY --from=build --chown=harness:harness /build/target/uct8086-ai-1.0.0.jar /app/app.jar

USER harness
EXPOSE 9081

# Actuator 健康检查（SecurityConfig 已放行 /actuator/health）
HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=10 \
    CMD curl -fsS http://127.0.0.1:9081/actuator/health >/dev/null || exit 1

# 通过 sh -c 展开 JAVA_OPTS / TZ，exec 保留 PID 1 信号处理
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Duser.timezone=${TZ:-Asia/Shanghai} -jar /app/app.jar"]
