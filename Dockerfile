FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY src ./src
COPY frontend/*.html frontend/*.css frontend/*.js frontend/*.svg ./frontend/
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /workspace/target/*.jar /app/app.jar
RUN mkdir -p /app/logs && chown 10001:10001 /app/logs
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
