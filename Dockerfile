# One build stage compiles every module; each service image copies only its own jar.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY ledger-common/pom.xml ledger-common/
COPY ledger-node/pom.xml ledger-node/
COPY catalog-service/pom.xml catalog-service/
COPY order-service/pom.xml order-service/
COPY payment-service/pom.xml payment-service/
RUN mvn -B -q dependency:go-offline -DexcludeArtifactIds=ledger-common || true
COPY . .
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]

FROM runtime AS ledger-node
COPY --from=build /src/ledger-node/target/ledger-node-*.jar /app/app.jar

FROM runtime AS catalog-service
COPY --from=build /src/catalog-service/target/catalog-service-*.jar /app/app.jar

FROM runtime AS order-service
COPY --from=build /src/order-service/target/order-service-*.jar /app/app.jar

FROM runtime AS payment-service
COPY --from=build /src/payment-service/target/payment-service-*.jar /app/app.jar
