import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

group = (findProperty("group") as? String)?.takeIf { it.isNotBlank() }
    ?: (property("GROUP") as String)
version = (findProperty("version") as? String)?.takeIf { it.isNotBlank() && it != "unspecified" }
    ?: (property("VERSION_NAME") as String)

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

publishing {
    publications {
        register<MavenPublication>("maven") {
            groupId = project.group.toString()
            artifactId = "albus-core"
            version = project.version.toString()
            from(components["java"])

            pom {
                name.set("Albus Core")
                description.set("Core Kotlin/JVM protocol, session, bridge, and push engine for the Albus Android SDK.")
                url.set("https://github.com/PlaybookMediaLLC/albus-android")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                scm {
                    connection.set("scm:git:git://github.com/PlaybookMediaLLC/albus-android.git")
                    developerConnection.set("scm:git:ssh://github.com/PlaybookMediaLLC/albus-android.git")
                    url.set("https://github.com/PlaybookMediaLLC/albus-android")
                }
            }
        }
    }
}
