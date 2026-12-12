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
        namespace = "com.nexustools.kphp.extensions"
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
            api(project(":extensions:curl"))
            api(project(":extensions:gd"))
            api(project(":extensions:hash"))
            api(project(":extensions:json"))
            api(project(":extensions:mbstring"))
            api(project(":extensions:mysqli"))
            api(project(":extensions:openssl"))
            api(project(":extensions:pcre"))
            api(project(":extensions:pdo"))
            api(project(":extensions:session"))
            api(project(":extensions:spl"))
            api(project(":extensions:xml"))
            api("com.nexustools.knode:common:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:fs:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:path:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:os:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:crypto:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:zlib:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:http:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:https:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:fetch:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:net:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:tls:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:url:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions:mysql:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions:htmlparser:0.1.0-SNAPSHOT")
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
