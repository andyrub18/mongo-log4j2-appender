plugins {
    kotlin("jvm") version "2.2.20"
    `maven-publish`
    kotlin("kapt") version "2.2.20"
    id("org.jetbrains.dokka") version "2.0.0"
}

group = "io.github.andyruban"
version = "0.1.3"

repositories {
    mavenCentral()
}

java {
    withSourcesJar()
    withJavadocJar() // Dokka will generate javadoc JAR
}

dependencies {
    // Do not force log4j-core on consumers; they already have it
    compileOnly("org.apache.logging.log4j:log4j-core:2.25.3")
    annotationProcessor("org.apache.logging.log4j:log4j-core:2.25.3")
    kapt("org.apache.logging.log4j:log4j-core:2.25.3")

    // API types you expose (Log4j annotations, kotlinx-datetime)
    api("org.apache.logging.log4j:log4j-api:2.25.2")
    api("org.jetbrains.kotlinx:kotlinx-datetime:0.7.1")

    // MongoDB Kotlin coroutine driver
    implementation(platform("org.mongodb:mongodb-driver-bom:5.7.0-beta0"))
    implementation("org.mongodb:mongodb-driver-kotlin-coroutine")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.2.20")

    testImplementation(kotlin("test"))
}

tasks.javadoc { enabled = false }

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])

            // Explicitly set coordinates
            groupId = "io.github.andyruban"
            artifactId = "mongo-log4j2-appender"
            version = project.version.toString()
        }
    }
}


kapt{
    correctErrorTypes = true
}

tasks.test {
    useJUnitPlatform()
}
kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-opt-in=kotlin.time.ExperimentalTime", )
    }
}