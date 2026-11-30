rootProject.name = "kphp"

fun parentHasIncludedBuild(targetName: String): Boolean {
    var parentGradle = gradle.parent
    while (parentGradle != null) {
        val matchedByBuild = try {
            parentGradle.includedBuilds.any { it.name == targetName }
        } catch (_: Throwable) {
            false
        }
        if (matchedByBuild) return true
        val matchedByDir = try {
            val baseDir = parentGradle.startParameter.projectDir ?: parentGradle.startParameter.currentDir
            baseDir != null && generateSequence(baseDir) { it.parentFile }
                .take(5)
                .any { file -> java.io.File(file, "lib/$targetName/settings.gradle.kts").isFile }
        } catch (_: Throwable) {
            false
        }
        if (matchedByDir) return true
        parentGradle = parentGradle.parent
    }
    return false
}

pluginManagement {
    if (gradle.parent == null) {
        includeBuild("lib/knode")
        includeBuild("lib/jitdynamo")
    }
    if (file("lib/knode/jest/gradle-plugin/build.gradle.kts").isFile) {
        includeBuild("lib/knode/jest/gradle-plugin") {
            name = "kphp-knode-jest-gradle-plugin"
        }
    }
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

if (!parentHasIncludedBuild("knode") && file("lib/knode/settings.gradle.kts").isFile) {
    includeBuild("lib/knode")
}
if (!parentHasIncludedBuild("jitdynamo") && file("lib/jitdynamo/settings.gradle.kts").isFile) {
    includeBuild("lib/jitdynamo")
}

include(":parser")
include(":optimizer")
include(":runtime")
include(":extension-abi")
include(":compiler")
include(":extensions")
listOf(
    "curl",
    "gd",
    "hash",
    "json",
    "mbstring",
    "mysqli",
    "openssl",
    "pcre",
    "pdo",
    "session",
    "spl",
    "xml"
).forEach { include(":extensions:$it") }
include(":sapi")
include(":gradle-plugin")
include(":tests")
