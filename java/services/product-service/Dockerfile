# ============================================================
# Stage 1: Build with Maven
# ============================================================
FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /app

COPY pom.xml ./
RUN mvn dependency:go-offline -q

COPY src ./src
COPY proto ./proto

RUN mvn clean package -DskipTests -q -Dos.detected.classifier=linux-x86_64

# ============================================================
# Stage 2: Runtime with JRE only (slim image)
# ============================================================
FROM eclipse-temurin:21-jre-alpine AS runtime
RUN apk add --no-cache --upgrade 'busybox>=1.37.0-r32' 'busybox-binsh>=1.37.0-r32' 'ssl_client>=1.37.0-r32' \
    'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0' 'openssl>=3.5.10-r0'

RUN apk add --no-cache wget && \
    addgroup -S appgroup && adduser -S appuser -G appgroup

COPY --from=builder /app/target/product-service-1.0.0-SNAPSHOT.jar app.jar

USER appuser

ENV JAVA_OPTS="-Xms256m -Xmx768m \
    -XX:+UseG1GC \
    -XX:MaxGCPauseMillis=200 \
    -XX:ActiveProcessorCount=2 \
    -XX:+ExitOnOutOfMemoryError \
    -Djava.security.egd=file:/dev/./urandom \
    -Dsun.net.inetaddr.ttl=60"

ENV SERVER_PORT=8081
ENV GRPC_PORT=9091

EXPOSE 8081 9091

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD wget -qO- http://localhost:${SERVER_PORT:-8081}/actuator/health/liveness || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
