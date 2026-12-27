import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

group = (findProperty("group") as? String)?.takeIf { it.isNotBlank() }
    ?: (property("GROUP") as String)
version = (findProperty("version") as? String)?.takeIf { it.isNotBlank() && it != "unspecified" }
    ?: (property("VERSION_NAME") as String)

android {
    namespace = "app.usealbus.android"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = JvmTarget.JVM_17.target
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.useJUnitPlatform()
        }
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api(project(":albus-core"))
    api(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.security.crypto)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = project.group.toString()
            artifactId = "albus-android"
            version = project.version.toString()

            afterEvaluate {
                from(components["release"])
            }

            pom {
                name.set("Albus Android SDK")
                description.set("Official Android SDK for the Albus in-app messenger, help center, feedback widget, and FCM push notifications.")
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
