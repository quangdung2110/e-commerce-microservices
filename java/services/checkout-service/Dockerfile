# Build stage
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -B -Dos.detected.classifier=linux-x86_64 \
    -Daether.connector.http.retryHandler.count=5 -Daether.connector.http.retryHandler.interval=10000
COPY proto ./proto
COPY src ./src
RUN mvn package -DskipTests -B -Dos.detected.classifier=linux-x86_64

# Runtime stage
FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache --upgrade 'busybox>=1.37.0-r32' 'busybox-binsh>=1.37.0-r32' 'ssl_client>=1.37.0-r32' \
    'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0' 'openssl>=3.5.10-r0'
RUN adduser -D -u 1001 checkout && \
    apk add --no-cache curl
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
USER checkout
EXPOSE 8080
# Liveness is process-only: a dependency outage must never restart instances; circuits and
# 503 problems handle it (docs/checkout/operations.md).
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -f http://localhost:8080/health/live || exit 1
ENV JAVA_OPTS="-XX:+UseG1GC -XX:MaxRAMPercentage=60.0 -XX:MaxGCPauseMillis=200 -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
