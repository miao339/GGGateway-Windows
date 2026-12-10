import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    application
}

kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    sourceSets {
        main {
            kotlin.srcDirs("vendor/GGGateway/Android/gateway/src/main/kotlin", "windows/src/main/kotlin")
            // The versioned vendor stays pristine; these two classes are traceable Windows overlays.
            kotlin.exclude("com/gggateway/gateway/PlaygroundClient.kt")
            kotlin.exclude("com/gggateway/gateway/LocalGateway.kt")
        }
        test { kotlin.srcDirs("vendor/GGGateway/Android/gateway/src/test/kotlin", "windows/src/test/kotlin") }
    }
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    sourceSets.main { java.srcDir("vendor/GGGateway/Android/gateway/src/main/java") }
    sourceSets.main { resources.srcDir("windows/src/main/resources") }
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.ktor:ktor-server-cio:3.3.3")
    implementation("io.netty:netty-codec-http2:4.1.141.Final")
    testImplementation(kotlin("test-junit"))
}

application { mainClass.set("com.gggateway.windows.CandidateMainKt") }
tasks.test {
    useJUnit()
    maxParallelForks = 1
    testLogging { events("passed", "skipped", "failed") }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
