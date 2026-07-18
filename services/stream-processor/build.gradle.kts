plugins {
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

repositories {
    maven("https://packages.confluent.io/maven/")
}

dependencies {
    implementation(project(":libs:telemetry-model"))
    implementation(project(":libs:schema"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.apache.kafka:kafka-clients")
    implementation("io.confluent:kafka-avro-serializer:7.8.0")
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:2.2.0")
    implementation("io.github.resilience4j:resilience4j-micrometer:2.2.0")
    runtimeOnly("com.clickhouse:clickhouse-jdbc:0.7.1:all")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:kafka:1.20.4")
    testImplementation("org.testcontainers:junit-jupiter:1.20.4")
}

tasks.jar {
    enabled = false
}
