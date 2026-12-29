# 网关运行镜像：分阶段按 Spring Boot 4 的 tools 模式拆层（dependencies / application 各自成 Docker 层）。
# 构建上下文为 backend/，需要先产出 build/libs/slotsync-<version>.jar（context 由 backend/.dockerignore 裁剪为仅该 jar）。
# 版本不写死在这里：Gradle 的 bootJar 产物名随 project.version 变化，由通配符匹配。

# 构建阶段：用官方 JRE 跑 jarmode tools 拆包，产物不进最终镜像。
FROM eclipse-temurin:25-jre AS builder
WORKDIR /builder

ARG JAR_FILE=build/libs/slotsync-*.jar
COPY ${JAR_FILE} application.jar

RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

# 运行阶段：每条 COPY 一个 Docker 层，顺序按变化频率从低到高。
FROM eclipse-temurin:25-jre
WORKDIR /application

COPY --from=builder /builder/extracted/dependencies/ ./
COPY --from=builder /builder/extracted/spring-boot-loader/ ./
COPY --from=builder /builder/extracted/snapshot-dependencies/ ./
COPY --from=builder /builder/extracted/application/ ./

ENTRYPOINT ["java", "-jar", "application.jar"]
