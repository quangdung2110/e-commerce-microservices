FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
RUN mvn -q -B -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl libc6 libc-bin libc-gconv-modules-extra locales \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --create-home payment
WORKDIR /app
COPY --from=build /workspace/target/payment-service-*.jar /app/payment-service.jar
USER 10001
ENV JAVA_OPTS="-Xms256m -Xmx768m -XX:+UseZGC -XX:+ZGenerational -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/payment-service.jar"]
