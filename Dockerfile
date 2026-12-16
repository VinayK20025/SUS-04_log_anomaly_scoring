FROM docker.io/library/maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /src
ARG SERVICE
COPY pom.xml .
COPY common common
COPY gateway-service gateway-service
COPY resource-service resource-service
COPY workflow-service workflow-service
COPY processing-service processing-service
COPY auxiliary-service auxiliary-service
COPY intake-service intake-service
COPY benchmark-tools/pom.xml benchmark-tools/pom.xml
RUN mvn -B -ntp -pl "${SERVICE}" -am -Dmaven.test.skip=true package && cp "${SERVICE}"/target/*-run.jar /service.jar

FROM docker.io/library/eclipse-temurin:17-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /app/data && chown -R 10001:10001 /app
WORKDIR /app
COPY --from=build /service.jar /app/service.jar
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-Xms32m -Xmx128m -XX:ActiveProcessorCount=2"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/service.jar"]
