// Puts FluxLimit's Redis module on its example's classpath without editing the checkout.
allprojects {
    if (path == ":examples:spring-boot") {
        afterEvaluate {
            dependencies.add("runtimeOnly", project(":fluxlimit-redis"))
        }
    }
}
