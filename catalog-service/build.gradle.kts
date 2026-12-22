plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)

    implementation(libs.boot.starter)
    implementation(libs.bundles.database.liquibase)

    testImplementation(libs.boot.starter.test)
}

description = "catalog-service"
