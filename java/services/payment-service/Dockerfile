FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
RUN mvn -q -B -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --create-home payment
WORKDIR /app
COPY --from=build /workspace/target/payment-service-*.jar /app/payment-service.jar
USER 10001
ENV JAVA_OPTS="-XX:+UseG1GC -XX:MaxRAMPercentage=60.0 -XX:MaxGCPauseMillis=200 -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/payment-service.jar"]
