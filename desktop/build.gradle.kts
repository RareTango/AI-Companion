plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

val appVersion = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")

dependencies {
    implementation(project(":core"))
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")
    implementation("org.slf4j:slf4j-nop:2.0.17")
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("com.raretango.aicompanion.desktop.MainKt")
    applicationName = "ai-companion"
}

// The web UI reuses the phone's avatar page (built-in girl, Live2D and VRM renderers) and
// ships the fine-tuning scripts, so the PC client is one file.
val bundled = layout.buildDirectory.dir("generated/bundled")
val bundle by tasks.registering(Sync::class) {
    from(file("../app/src/main/assets/avatar")) { into("web/avatar") }
    from(file("../trainer")) {
        into("trainer")
        exclude("**/__pycache__/**", "**/.venv/**", "**/out/**")
    }
    from(file("../voice")) {
        into("voice")
        exclude("**/__pycache__/**")
    }
    into(bundled)
}
sourceSets["main"].resources.srcDir(bundled)
tasks.named("processResources") { dependsOn(bundle) }

tasks.processResources {
    filesMatching("version.properties") { expand("version" to appVersion) }
}

// One runnable file: java -jar ai-companion-pc.jar
val fatJar by tasks.registering(Jar::class) {
    archiveFileName.set("ai-companion-pc.jar")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    manifest { attributes("Main-Class" to "com.raretango.aicompanion.desktop.MainKt", "Implementation-Version" to appVersion) }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets["main"].output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC", "META-INF/versions/9/module-info.class", "module-info.class")
    }
}

tasks.test { useJUnitPlatform() }
