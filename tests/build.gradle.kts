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
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation(project(":parser"))
                implementation(project(":optimizer"))
                implementation(project(":runtime"))
                implementation(project(":extension-abi"))
                implementation(project(":compiler"))
                implementation(project(":extensions"))
                implementation(project(":sapi"))
                implementation("com.nexustools.jitdynamo:ir:0.1.0-SNAPSHOT")
                implementation("com.nexustools.jitdynamo:runtime-spi:0.1.0-SNAPSHOT")
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    timeoutMs.set(180_000L)
}
