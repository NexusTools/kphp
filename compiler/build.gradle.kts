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
        namespace = "com.nexustools.kphp.compiler"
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
    applyDefaultHierarchyTemplate {
        common {
            group("native") {
                group("desktopNative") {
                    withMingw()
                    withLinux()
                    withMacos()
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":parser"))
            api(project(":optimizer"))
            api(project(":runtime"))
            api(project(":extension-abi"))
            api("com.nexustools.jitdynamo:ir:0.1.0-SNAPSHOT")
            api("com.nexustools.jitdynamo:runtime-spi:0.1.0-SNAPSHOT")
            api("com.nexustools.jitdynamo:interpreter:0.1.0-SNAPSHOT")
            api("com.nexustools.jitdynamo:aot-java:0.1.0-SNAPSHOT")
            api("com.nexustools.jitdynamo:aot-kotlin:0.1.0-SNAPSHOT")
            api("com.nexustools.jitdynamo:classwrapper:0.1.0-SNAPSHOT")
            api("com.nexustools.knode:common:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:fs:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:path:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:os:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:crypto:0.1.0-SNAPSHOT")
        }
        jvmMain.dependencies {
            api("com.nexustools.jitdynamo:jvm:0.1.0-SNAPSHOT")
        }
        named("desktopNativeMain").dependencies {
            api("com.nexustools.jitdynamo:native:0.1.0-SNAPSHOT")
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
