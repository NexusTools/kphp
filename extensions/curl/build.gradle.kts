import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    id("com.nexustools.knode.jest")
    jacoco
}

group = "com.nexustools.kphp.extensions"

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    android {
        namespace = "com.nexustools.kphp.extensions.curl"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        withHostTestBuilder {
            sourceSetTreeName = "jest"
        }.configure {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    iosArm64()
    iosSimulatorArm64()
    mingwX64()
    linuxX64()
    linuxArm64()
    macosArm64()

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            api(project(":extension-abi"))
            api(project(":runtime"))
            api("com.nexustools.knode:common:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:fetch:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:http:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:https:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:net:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:tls:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:url:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:zlib:0.1.0-SNAPSHOT")
        }
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    timeoutMs.set(60_000L)
}
