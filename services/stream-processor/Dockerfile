FROM eclipse-temurin:21-jre
WORKDIR /app
COPY services/stream-processor/build/libs/*.jar app.jar
EXPOSE 8082
ENTRYPOINT ["java", "-jar", "app.jar"]
