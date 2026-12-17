FROM maven:3.10.2-eclipse-temurin-21 AS build
WORKDIR /build
COPY java-service/pom.xml .
COPY java-service/src/main ./src/main
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /build/target/java-service-*.jar ./service.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/service.jar"]
