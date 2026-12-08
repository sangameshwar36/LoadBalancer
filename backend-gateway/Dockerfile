# SmartLB-AI backend-gateway: build with Maven, run on a slim JRE.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package && cp target/backend-gateway-*.jar /app.jar

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN groupadd --system smartlb && useradd --system --gid smartlb --home /app smartlb \
    && mkdir -p /app/data && chown smartlb:smartlb /app/data
COPY --from=build /app.jar /app/app.jar
USER smartlb
# H2 file DB lives in /app/data (mount a volume there); ML_ENGINE_URL etc. come from the environment.
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
