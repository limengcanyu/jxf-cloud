# 通用运行时镜像：任意服务的 *-execute.jar 都可以用它构建
#
#   docker build -t athena/athena-gateway:1.0.0-SNAPSHOT \
#     --build-arg JAR_FILE=platform/athena-gateway/target/athena-gateway-1.0.0-SNAPSHOT-execute.jar .
#
# Boot 4 的 `tools extract --layers` 产出的是「瘦 jar + lib 目录」结构：
#   extracted/application/app.jar  主 jar（名字沿用构建阶段复制进来的 app.jar），Class-Path 指向 lib/
#   extracted/dependencies/lib/    第三方依赖（变更频率低，单独成层）
#   extracted/application/lib/     本工程的 SNAPSHOT 模块
# 所以入口是普通 `java -jar app.jar`，不是 JarLauncher。

FROM eclipse-temurin:25-jre AS builder
WORKDIR /build
ARG JAR_FILE
COPY ${JAR_FILE} app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination extracted

FROM eclipse-temurin:25-jre
WORKDIR /app

# 非 root 运行。temurin 镜像已占用 1000（ubuntu 用户），这里用 10001
RUN groupadd --gid 10001 app \
    && useradd --uid 10001 --gid app --create-home --shell /bin/sh app \
    && mkdir -p /app/logs \
    && chown -R app:app /app

COPY --from=builder /build/extracted/dependencies/lib/ ./lib/
COPY --from=builder /build/extracted/application/ ./

RUN chown -R app:app /app
USER app

ENV LOG_PATH=/app/logs \
    TZ=Asia/Shanghai \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Shanghai"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]