FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
COPY README.md .
# Unit tests run in CI / locally (`mvn test`); the image build only packages.
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 gateway
COPY --from=build /src/target/uc-federation-gateway.jar /opt/gateway/uc-federation-gateway.jar
USER gateway
EXPOSE 8090
ENV GATEWAY_CONFIG=/etc/gateway/federation.yaml
HEALTHCHECK --interval=5s --timeout=5s --retries=20 \
  CMD curl -fs http://localhost:8090/health || exit 1
ENTRYPOINT ["java", "-jar", "/opt/gateway/uc-federation-gateway.jar"]
