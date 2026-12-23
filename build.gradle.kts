plugins {
    id("com.diffplug.spotless") version "7.0.4" apply false
    id("org.springframework.boot") version "3.4.1" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
}

subprojects {
    // aggregator dirs hold no code
    if (childProjects.isNotEmpty()) return@subprojects

    apply(plugin = "java-library")
    apply(plugin = "checkstyle")
    apply(plugin = "com.diffplug.spotless")

    group = "com.traya"
    version = "0.1.0-SNAPSHOT"

    // the spring boot version wins over the one each module asks for
    extra["testcontainers.version"] = "1.21.4"

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(21)
        }
    }

    extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            target("src/**/*.java")
            palantirJavaFormat()
            removeUnusedImports()
        }
    }

    extensions.configure<CheckstyleExtension> {
        toolVersion = "10.21.1"
        configFile = rootProject.file("config/checkstyle/checkstyle.xml")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }
}
