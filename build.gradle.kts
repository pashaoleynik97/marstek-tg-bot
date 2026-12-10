plugins {
    kotlin("jvm") version "2.1.21"
    kotlin("plugin.serialization") version "2.1.21"
    id("com.gradleup.shadow") version "8.3.6"
    application
}

group = "com.mthkr"
version = "1.0-SNAPSHOT"

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("io.github.kotlin-telegram-bot.kotlin-telegram-bot:telegram:6.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
    implementation("com.charleskorn.kaml:kaml:0.57.0")
    implementation("org.slf4j:slf4j-simple:2.0.12")
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("com.mthkr.MainKt")
}

tasks.test {
    useJUnitPlatform { excludeTags("infographic-preview") }
    systemProperty("java.awt.headless", "true")
}

// On-demand: renders sample infographics to build/infographics/ for visual review.
val previewInfographics by tasks.registering(Test::class) {
    description = "Renders sample infographics to build/infographics/"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("infographic-preview") }
    systemProperty("java.awt.headless", "true")
    systemProperty("infographic.outDir", layout.buildDirectory.dir("infographics").get().asFile.absolutePath)
    outputs.upToDateWhen { false }
}

tasks.shadowJar {
    archiveClassifier.set("all")
    manifest {
        attributes["Main-Class"] = "com.mthkr.MainKt"
        attributes["Implementation-Version"] = project.version.toString()
    }
}