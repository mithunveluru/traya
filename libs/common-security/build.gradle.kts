plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    // fixtures only: token minting must never reach a shipped jar
    testFixturesImplementation("com.nimbusds:nimbus-jose-jwt:9.47")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
