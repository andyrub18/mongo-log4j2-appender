import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar

plugins {
    kotlin("jvm") version "2.4.20"
    kotlin("kapt") version "2.4.20"
    id("org.jetbrains.dokka") version "2.2.0"
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "io.github.andyrub18"
version = "0.4.0"

repositories {
    mavenCentral()
}

dependencies {
    // Do not force log4j-core on consumers; they already have it
    compileOnly("org.apache.logging.log4j:log4j-core:2.26.1")
    kapt("org.apache.logging.log4j:log4j-core:2.26.1")

    // The public API (the appender and its builder) is built on Log4j types
    api("org.apache.logging.log4j:log4j-api:2.26.1")
    // Optional: its values are stored when the application has the library, which then provides it
    compileOnly("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")

    // MongoDB synchronous driver: one worker thread writes everything (see CONTRIBUTING, "How an event travels")
    implementation(platform("org.mongodb:mongodb-driver-bom:5.13.0"))
    implementation("org.mongodb:mongodb-driver-sync")
    // Reads Kotlin classes' own description (@Metadata) to find their properties; same version as the Kotlin plugin
    implementation(kotlin("metadata-jvm"))

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    // log4j-core is compileOnly for consumers, but the tests need a real Log4j runtime
    testImplementation("org.apache.logging.log4j:log4j-core:2.26.1")
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
    testImplementation("org.testcontainers:testcontainers-mongodb")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
}

// Maven Central (Central Portal). Credentials and the signing key are read from ~/.gradle/gradle.properties:
// mavenCentralUsername, mavenCentralPassword, signingInMemoryKey, signingInMemoryKeyPassword
mavenPublishing {
    publishToMavenCentral()
    // Sign whenever a key is configured, so publishToMavenLocal still works without one;
    // the Central Portal rejects unsigned uploads at validation, so nothing unsigned can be released
    if (providers.gradleProperty("signingInMemoryKey").isPresent ||
        providers.gradleProperty("signing.keyId").isPresent
    ) {
        signAllPublications()
    }

    coordinates("io.github.andyrub18", "mongo-log4j2-appender", version.toString())
    configure(
        KotlinJvm(
            javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
            sourcesJar = SourcesJar.Sources(),
        )
    )

    pom {
        name.set("Mongo Log4j2 Appender")
        description.set("A Log4j 2 appender that writes log events to MongoDB as structured, queryable documents")
        inceptionYear.set("2025")
        url.set("https://github.com/andyrub18/mongo-log4j2-appender")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("andyrub18")
                name.set("Anderson Ruban")
                url.set("https://github.com/andyrub18")
            }
        }
        scm {
            url.set("https://github.com/andyrub18/mongo-log4j2-appender")
            connection.set("scm:git:https://github.com/andyrub18/mongo-log4j2-appender.git")
            developerConnection.set("scm:git:ssh://git@github.com/andyrub18/mongo-log4j2-appender.git")
        }
    }
}


kapt{
    correctErrorTypes = true
}

tasks.test {
    useJUnitPlatform()
}

// Runs the tests on another MongoDB driver: ./gradlew test -PtestMongoDriver=4.10.2. An application whose build
// manages the driver's version, as Spring Boot does, runs the appender on that version; the library itself stays
// compiled against the BOM's version, as published. See CONTRIBUTING, "MongoDB driver 4.10 or later".
providers.gradleProperty("testMongoDriver").orNull?.let { driver ->
    configurations.matching { it.name == "testCompileClasspath" || it.name == "testRuntimeClasspath" }.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.mongodb" && requested.name != "mongodb-driver-bom") useVersion(driver)
        }
    }
}
kotlin {
    // Every public declaration must say so explicitly, so nothing joins the library's API by accident
    explicitApi()
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-opt-in=kotlin.time.ExperimentalTime" )
    }
}