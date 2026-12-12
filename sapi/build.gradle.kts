import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.nexustools.knode.jest")
    jacoco
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    mingwX64()
    linuxX64()
    linuxArm64()
    macosArm64()

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            api(project(":runtime"))
            api(project(":extension-abi"))
            api(project(":compiler"))
            api(project(":extensions"))
            api("com.nexustools.knode:common:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:fs:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:path:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:os:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:net:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:http:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:https:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:url:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:crypto:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:zlib:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.modules:readline:0.1.0-SNAPSHOT")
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
