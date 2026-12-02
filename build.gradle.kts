group = "no.nav.syfo"
version = "1.0.0"

plugins {
    id("application")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.shadow)
    alias(libs.plugins.swagger.generator) apply true
    alias(libs.plugins.ktlint)
}

application {
    mainClass.set("no.nav.syfo.ApplicationKt")
}

repositories {
    mavenCentral()
    maven {
        url = uri("https://github-package-registry-mirror.gc.nav.no/cached/maven-release")
    }
    dependencies {
        implementation(libs.kotlin.stdlib)

        implementation(libs.kotlinx.coroutines.slf4j)
        implementation(libs.prometheus.simpleclient.hotspot)
        implementation(libs.prometheus.simpleclient.common)

        implementation(libs.ktor.server.core)
        implementation(libs.ktor.server.netty)
        constraints {
            implementation(libs.netty.codec.http) {
                because("Due to vulnerabilities in netty pulled in by ktor 3.4.x")
            }
        }
        implementation(libs.ktor.server.auth)
        implementation(libs.ktor.server.auth.jwt)
        implementation(libs.ktor.server.content.negotiation)
        implementation(libs.ktor.server.cors)
        implementation(libs.ktor.server.call.id)
        implementation(libs.ktor.server.status.pages)
        implementation(libs.ktor.client.core)
        implementation(libs.ktor.client.apache5)

        implementation(libs.ktor.client.content.negotiation)
        implementation(libs.ktor.serialization.jackson)

        implementation(libs.kafka)
        constraints {
            implementation(libs.snappy.java) {
                because("override transient from org.apache.kafka:kafka_2.12")
            }
        }

        implementation(libs.logback.classic)
        implementation(libs.logstash.logback.encoder)

        implementation(libs.jackson.module.kotlin)
        implementation(libs.jackson.dataformat.xml)
        implementation(libs.jackson.datatype.jsr310)

        implementation(libs.hikaricp)
        implementation(libs.flyway.database.postgresql)
        compileOnly(libs.flyway.core)
        implementation(libs.postgresql)
        implementation(libs.postgres.socket.factory)
        implementation(libs.google.oauth.client)
        implementation(libs.koin.ktor)
        implementation(libs.koin.logger.slf4j)

        swaggerUI(libs.swagger.ui)
        testImplementation(libs.koin.test)
        testImplementation(libs.kotlin.test)
        testImplementation(libs.kluent)
        testImplementation(libs.mockk)
        testImplementation(libs.testcontainers.postgresql)
        constraints {
            implementation(libs.commons.compress) {
                because("Due to vulnerabilities from org.testcontainers:postgresql")
            }
        }
        testImplementation(libs.nimbus.jose.jwt)
        testImplementation(libs.ktor.client.mock)
        testImplementation(libs.ktor.server.test.host) {
            exclude(group = "org.eclipse.jetty")
        }
        testImplementation(libs.kotest.runner.junit5)
        testImplementation(libs.kotest.assertions.core)
        testImplementation(libs.kotest.property)
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    }

    swaggerSources {
        create("dinesykmeldte-backend").apply {
            setInputFile(file("api/oas3/dinesykmeldte-backend-api.yaml"))
        }
    }

    tasks {
        generateSwaggerUI {
            val output: Provider<Directory> = layout.buildDirectory.dir("/resources/main/api")
            outputDir = output.get().asFile
            dependsOn("jar")
        }

        shadowJar {
            filesMatching("META-INF/services/**") {
                duplicatesStrategy = DuplicatesStrategy.INCLUDE
            }
            mergeServiceFiles()
            archiveBaseName.set("app")
            archiveClassifier.set("")
            isZip64 = true
            manifest {
                attributes(
                    mapOf(
                        "Main-Class" to "no.nav.syfo.ApplicationKt",
                        "Multi-Release" to "true",
                    ),
                )
            }
        }

        test {
            useJUnitPlatform {
            }
            testLogging {
                events("skipped", "failed")
                showStackTraces = true
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
        named("check") {
            dependsOn("ktlintCheck")
        }
    }
}
