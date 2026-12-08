plugins {
    kotlin("jvm") version "2.1.20"
    application
}

group = "io.github.vahid01"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.2")
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.16")

    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("io.github.vahid01.indexer.MainKt")
}

tasks.test {
    useJUnitPlatform()
}
