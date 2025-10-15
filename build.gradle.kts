plugins {
    kotlin("jvm") version "2.2.20"
    `maven-publish`
    kotlin("kapt") version "2.2.20"
//    signing
    id("org.jetbrains.dokka") version "2.0.0"
//    id("io.github.gradle-nexus.publish-plugin") version "2.0.0"
}

group = "io.github.andyruban"
version = "0.1.0"

repositories {
    mavenCentral()
}

java {
    withSourcesJar()
    withJavadocJar() // Dokka will generate javadoc JAR
}

dependencies {
    // Do not force log4j-core on consumers; they already have it
    compileOnly("org.apache.logging.log4j:log4j-core:2.25.2")
    annotationProcessor("org.apache.logging.log4j:log4j-core:2.25.2")
    kapt("org.apache.logging.log4j:log4j-core:2.25.2")

    // API types you expose (Log4j annotations, kotlinx-datetime)
    api("org.apache.logging.log4j:log4j-api:2.25.2")
    api("org.jetbrains.kotlinx:kotlinx-datetime:0.7.1")

    // MongoDB Kotlin coroutine driver
    implementation(platform("org.mongodb:mongodb-driver-bom:5.6.1"))
    implementation("org.mongodb:mongodb-driver-kotlin-coroutine")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.2.20")

    testImplementation(kotlin("test"))
}

tasks.javadoc { enabled = false }

tasks.named<Jar>("javadocJar") {
//    dependsOn("dokkaGenerateModuleJavadoc")
//    from(layout.buildDirectory.dir("dokka/javadoc"))
}

// I'll do a local publish first to verify everything works
// Then uncomment the rest of the publishing block to publish to Maven Central
publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])

            // Explicitly set coordinates
            groupId = "io.github.andyruban"
            artifactId = "mongo-log4j2-appender"
            version = "0.1.0"
        }
    }
}

//publishing {
//    publications {
//        create<MavenPublication>("mavenJava") {
//            from(components["java"])
//            pom {
//                name.set("Mongo Log4j2 Appender")
//                description.set("A performant MongoDB appender for Log4j2 (Kotlin coroutines).")
//                url.set("https://github.com/AndyRuban/mongo-log4j2-appender")
//                licenses {
//                    license {
//                        name.set("Apache-2.0")
//                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
//                    }
//                }
//                developers {
//                    developer {
//                        id.set("andyruban")
//                        name.set("Andy Ruban")
//                        url.set("https://github.com/AndyRuban")
//                    }
//                }
//                scm {
//                    url.set("https://github.com/AndyRuban/mongo-log4j2-appender")
//                    connection.set("scm:git:https://github.com/AndyRuban/mongo-log4j2-appender.git")
//                    developerConnection.set("scm:git:ssh://git@github.com/AndyRuban/mongo-log4j2-appender.git")
//                }
//            }
//        }
//    }
//}
//
//signing {
//    useInMemoryPgpKeys(
//        findProperty("signing.keyId") as String?,
//        findProperty("signing.key") as String?,
//        findProperty("signing.password") as String?
//    )
//    sign(publishing.publications)
//}
//
//nexusPublishing {
//    repositories {
//        sonatype {
//            stagingProfileId.set(findProperty("sonatypeStagingProfileId") as String?)
//            username.set(findProperty("ossrhUsername") as String?)
//            password.set(findProperty("ossrhPassword") as String?)
//        }
//    }
//}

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