plugins {
    alias(libs.plugins.spring.boot)
}

description = "user-service"

dependencies {
    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)

    implementation(libs.jspecify)

    implementation(project(":shared-libs:shared-exception"))
    implementation(project(":shared-libs:shared-security"))

    implementation(libs.bundles.web)
    implementation(libs.bundles.database.liquibase)

    implementation(libs.jjwt.api)
    runtimeOnly(libs.jjwt.impl)
    runtimeOnly(libs.jjwt.jackson)

    implementation(libs.boot.starter.data.redis)

    testImplementation(libs.bundles.test.web)
    testImplementation(libs.bundles.test.infrastructure)
}
