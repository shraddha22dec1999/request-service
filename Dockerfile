# Needs the portal-common sources as a named build context, for example:
#   docker build --build-context portal-common=../portal-common -t ssp-request-service .
# docker-compose.yml in self-service-portal does this for you.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY --from=portal-common pom.xml /common/pom.xml
COPY --from=portal-common src /common/src
RUN mvn -B -q -f /common/pom.xml -DskipTests install
COPY pom.xml .
COPY src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 1001 app
COPY --from=build /src/target/request-service.jar app.jar
USER app
EXPOSE 8082
ENTRYPOINT ["java","-jar","app.jar"]
