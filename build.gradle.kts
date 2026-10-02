plugins {
    kotlin("jvm") version "2.4.20"
    `maven-publish`
    kotlin("kapt") version "2.4.20"
    id("org.jetbrains.dokka") version "2.0.0"
}

group = "io.github.andyruban"
version = "0.2.0"

repositories {
    mavenCentral()
}

java {
    withSourcesJar()
    withJavadocJar() // Dokka will generate javadoc JAR
}

dependencies {
    // Do not force log4j-core on consumers; they already have it
    compileOnly("org.apache.logging.log4j:log4j-core:2.26.1")
    annotationProcessor("org.apache.logging.log4j:log4j-core:2.26.1")
    kapt("org.apache.logging.log4j:log4j-core:2.26.1")

    // API types you expose (Log4j annotations, kotlinx-datetime)
    api("org.apache.logging.log4j:log4j-api:2.26.1")
    api("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")

    // MongoDB Kotlin coroutine driver
    implementation(platform("org.mongodb:mongodb-driver-bom:5.13.0"))
    implementation("org.mongodb:mongodb-driver-kotlin-coroutine")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.3.21")

    testImplementation(kotlin("test"))
    // log4j-core is compileOnly for consumers, but the tests need a real Log4j runtime
    testImplementation("org.apache.logging.log4j:log4j-core:2.26.1")
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
    testImplementation("org.testcontainers:testcontainers-mongodb")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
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
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-opt-in=kotlin.time.ExperimentalTime" )
    }
}