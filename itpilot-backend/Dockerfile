FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN apk add --no-cache poppler-utils && addgroup -S itpilot && adduser -S -G itpilot itpilot
COPY --from=build /build/target/itpilot-backend-*.jar /app/itpilot.jar
USER itpilot
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/itpilot.jar"]
