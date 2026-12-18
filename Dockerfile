# syntax=docker/dockerfile:1
FROM maven:3.9.6-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./
RUN --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml,required=true \
    mvn -B -ntp dependency:go-offline

COPY src ./src
RUN --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml,required=true \
    mvn -B -ntp -DskipTests clean package

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 storage && useradd --uid 10001 --gid 10001 --no-create-home storage \
    && install -d -m 0755 /var/lib/vigo \
    && install -d -o 10001 -g 10001 -m 0700 /var/lib/vigo/storage /app \
    && chown 10001:10001 /var/lib/vigo
LABEL logging="true"
ENV LOGGING_VECTOR_MODE=docker
WORKDIR /app
COPY --from=build --chown=10001:10001 /build/target/storage-0.0.1-SNAPSHOT.jar app.jar
USER 10001:10001
VOLUME /var/lib/vigo/storage
EXPOSE 8082 9082
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 CMD curl --fail --silent http://localhost:9082/actuator/health/readiness || exit 1
ENTRYPOINT ["java","-XX:MaxRAMPercentage=70","-Djava.io.tmpdir=/tmp","-jar","/app/app.jar"]
