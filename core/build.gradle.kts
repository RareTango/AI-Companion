plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

// Target Java 17 bytecode without pinning a toolchain, so any JDK 17+ can build it.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api("com.anthropic:anthropic-java:3.17.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    api("com.fasterxml.jackson.core:jackson-databind:2.19.4")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
