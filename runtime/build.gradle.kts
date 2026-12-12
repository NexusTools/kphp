import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    id("com.nexustools.knode.jest")
    jacoco
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    android {
        namespace = "com.nexustools.kphp.runtime"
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
            api(project(":parser"))
            api(project(":optimizer"))
            api("com.nexustools.jitdynamo:runtime-spi:0.1.0-SNAPSHOT")
            api("com.nexustools.knode:common:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:fs:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:path:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:os:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:dns:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:net:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:crypto:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:child-process:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:timers:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:stream:0.1.0-SNAPSHOT")
            api(libs.kotlinx.coroutines.core)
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
