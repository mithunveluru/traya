FROM eclipse-temurin:21-jre
WORKDIR /app
COPY services/api-bff/build/libs/*.jar app.jar
EXPOSE 8084
ENTRYPOINT ["java", "-jar", "app.jar"]
