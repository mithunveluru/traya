plugins {
    id("org.springframework.boot")
    id("io.spring.dependency-management")
    id("com.google.protobuf") version "0.9.4"
}

repositories {
    maven("https://packages.confluent.io/maven/")
}

dependencies {
    implementation(project(":libs:telemetry-model"))
    implementation(project(":libs:schema"))
    implementation(project(":libs:common-security"))
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.apache.kafka:kafka-clients")
    implementation("io.confluent:kafka-avro-serializer:7.8.0")
    // 1.3.2 is the last line generated against protobuf-java 3.x, matching protoc below
    implementation("io.opentelemetry.proto:opentelemetry-proto:1.3.2-alpha")
    implementation(platform("io.grpc:grpc-bom:1.68.1"))
    implementation("io.grpc:grpc-netty-shaded")
    implementation("io.grpc:grpc-protobuf")
    implementation("io.grpc:grpc-stub")
    implementation("com.google.protobuf:protobuf-java:3.25.5")
    implementation("org.xerial.snappy:snappy-java:1.1.10.7")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.testcontainers:kafka:1.20.4")
    testImplementation("org.testcontainers:junit-jupiter:1.20.4")
    testImplementation(platform("io.opentelemetry:opentelemetry-bom:1.45.0"))
    testImplementation("io.opentelemetry:opentelemetry-sdk")
    testImplementation("io.opentelemetry:opentelemetry-exporter-otlp")
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:3.25.5"
    }
}

// generated protobuf code fails style checks
tasks.withType<Checkstyle>().configureEach {
    exclude("**/promrw/proto/**")
}

tasks.jar {
    enabled = false
}
