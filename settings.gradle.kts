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
    fun realBuildDir(path: String): String =
        file(path).let { if (it.exists()) it.toPath().toRealPath().toString() else path }

    if (file("lib/knode/jest/gradle-plugin/build.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode/jest/gradle-plugin")) {
            name = if (gradle.parent == null) "knode-jest-gradle-plugin" else "kphp-knode-jest-gradle-plugin"
        }
    }
    if (gradle.parent == null) {
        includeBuild(realBuildDir("lib/knode"))
        includeBuild(realBuildDir("lib/jitdynamo"))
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

fun realBuildDir(path: String): String =
    file(path).let { if (it.exists()) it.toPath().toRealPath().toString() else path }

fun realDirFile(file: java.io.File): java.io.File =
    if (file.exists()) file.toPath().toRealPath().toFile() else file.canonicalFile

if (!parentHasIncludedBuild("knode") && file("lib/knode/jest/gradle-plugin/settings.gradle.kts").isFile) {
    val canonicalJestDir = realDirFile(file("lib/knode/jest/gradle-plugin"))
    val ancestorHasDirectJestPlugin = run {
        var p = gradle.parent
        var found = false
        while (p != null && !found) {
            found = runCatching {
                p.includedBuilds.any { realDirFile(it.projectDir) == canonicalJestDir }
            }.getOrElse { false }
            p = p.parent
        }
        found
    }
    if (!ancestorHasDirectJestPlugin) {
        val buildName = if (gradle.parent == null) "knode-jest-gradle-plugin" else "kphp-knode-jest-gradle-plugin"
        val selfIdentity = runCatching {
            gradle.javaClass.getMethod("getIdentityPath").invoke(gradle)?.toString()
        }.getOrNull().orEmpty().trimStart(':')
        val childIdentity = if (selfIdentity.isEmpty()) buildName else "$selfIdentity:$buildName"
        val targetProjectPath = if (gradle.parent == null) ":" else ":${childIdentity.replace(Regex("[^A-Za-z0-9_-]"), "_")}"
        includeBuild(realBuildDir("lib/knode/jest/gradle-plugin")) {
            name = buildName
            dependencySubstitution {
                substitute(module("com.nexustools.knode.jest:knode-jest-gradle-plugin")).using(project(targetProjectPath))
            }
        }
    }
}
if (!parentHasIncludedBuild("knode") && file("lib/knode/settings.gradle.kts").isFile) {
    includeBuild(realBuildDir("lib/knode"))
}
if (!parentHasIncludedBuild("jitdynamo") && file("lib/jitdynamo/settings.gradle.kts").isFile) {
    includeBuild(realBuildDir("lib/jitdynamo"))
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
