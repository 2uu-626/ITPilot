FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S itpilot && adduser -S -G itpilot itpilot
COPY --from=build /build/target/itpilot-mcp-server.jar /app/mcp.jar
USER itpilot
ENTRYPOINT ["java", "-jar", "/app/mcp.jar"]
