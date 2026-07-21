plugins {
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

repositories {
    maven("https://packages.confluent.io/maven/")
}

dependencies {
    implementation(project(":libs:schema"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.apache.kafka:kafka-clients")
    implementation("io.confluent:kafka-avro-serializer:7.8.0")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("com.clickhouse:clickhouse-jdbc:0.7.1:all")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    testImplementation(testFixtures(project(":libs:common-security")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("au.com.dius.pact.provider:junit5:4.6.17")
    testImplementation("org.testcontainers:kafka:1.20.4")
    testImplementation("org.testcontainers:postgresql:1.20.4")
    testImplementation("org.testcontainers:junit-jupiter:1.20.4")
}

tasks.register<JavaExec>("mintToken") {
    group = "traya"
    description = "Print a signed local-dev JWT (usage: -Ptenant=tnt_local -Prole=responder)"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.traya.security.TokenMint"
    args(
        providers.gradleProperty("tenant").getOrElse("tnt_local"),
        providers.gradleProperty("role").getOrElse("responder"),
    )
}

tasks.jar {
    enabled = false
}
