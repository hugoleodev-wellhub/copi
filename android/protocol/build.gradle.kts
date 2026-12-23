// Pure Kotlin/JVM library: no Android dependencies, so `./gradlew :protocol:test` runs anywhere.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // Small on purpose: the largest legitimate frame is 10 MB, so a decoder that materialises
    // ignored data (e.g. a JsonElement per array element) runs out of memory and fails the tests.
    maxHeapSize = "256m"
}
