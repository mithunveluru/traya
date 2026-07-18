FROM eclipse-temurin:21-jre
WORKDIR /app
COPY services/telemetry-gateway/build/libs/*.jar app.jar
EXPOSE 8085
ENTRYPOINT ["java", "-jar", "app.jar"]
