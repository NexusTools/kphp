import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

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
        namespace = "com.nexustools.kphp.abi"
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

    val desktopTargets = setOf("mingwX64", "linuxX64", "linuxArm64", "macosArm64")
    targets.withType<KotlinNativeTarget>().configureEach {
        if (name in desktopTargets) {
            compilations.getByName("main").cinterops.create("kphp_c_abi") {
                definitionFile.set(file("src/nativeInterop/cinterop/kphp_c_abi.def"))
                includeDirs(file("src/nativeMain/resources/include"))
            }
        }
    }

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
            api(project(":optimizer"))
            api("com.nexustools.jitdynamo:ir:0.1.0-SNAPSHOT")
            api("com.nexustools.jitdynamo:runtime-spi:0.1.0-SNAPSHOT")
            implementation("com.nexustools.knode:common:0.1.0-SNAPSHOT")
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
    timeoutMs.set(30_000L)
}
