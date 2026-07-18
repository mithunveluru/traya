plugins {
    `java-library`
    id("com.github.davidmc24.gradle.plugin.avro") version "1.9.1"
}

repositories {
    maven("https://packages.confluent.io/maven/")
}

dependencies {
    api(project(":libs:telemetry-model"))
    api("org.apache.avro:avro:1.11.4")
    implementation("io.confluent:kafka-schema-registry-client:7.8.0")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

sourceSets {
    main {
        resources {
            srcDir("src/main/avro")
        }
    }
}

// generated avro code fails style checks
tasks.withType<Checkstyle>().configureEach {
    exclude("**/avro/**")
}

tasks.register<JavaExec>("registerSchemas") {
    group = "traya"
    description = "Register topic schemas with the local schema registry"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.traya.schema.SchemaRegistrar"
    args(providers.gradleProperty("registryUrl").getOrElse("http://localhost:8081"))
}
