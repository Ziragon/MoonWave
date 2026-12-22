plugins {
    alias(libs.plugins.spring.boot) apply false
}

val springBootBom = libs.spring.boot.bom

subprojects {
    pluginManager.apply("java-library")

    group = "com.spotilike"
    version = "1.0.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }

    dependencies {
        "implementation"(platform(springBootBom))

        "annotationProcessor"(platform(springBootBom))
        "testAnnotationProcessor"(platform(springBootBom))
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.add("-parameters")
    }

    tasks.withType<Javadoc>().configureEach {
        options.encoding = "UTF-8"
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
