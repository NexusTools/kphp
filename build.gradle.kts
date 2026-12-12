import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import java.io.File

plugins {
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    id("com.nexustools.knode.jest") apply false
    jacoco
}

configure<JacocoPluginExtension> {
    toolVersion = "0.8.16"
}

allprojects {
    group = "com.nexustools.kphp"
    version = "0.1.0-SNAPSHOT"
}

val forbiddenPatterns = listOf(
    "wordpress",
    "wp_head",
    "wp_footer",
    "wp-config",
    "wp-admin",
    "wp-login",
    "wp_capabilities",
    "GimpFilterPreset",
    "RasterBlendPreset",
    "AbstractAiTool",
    "hacanvas",
    "TODO(\"Not yet implemented\")"
)

tasks.register("checkNoFrameworkFastpaths") {
    group = "verification"
    description = "Audits all kphp main source files to guarantee ZERO WordPress or framework-specific fastpaths and ZERO TODO stubs."
    doLast {
        val violations = mutableListOf<String>()
        projectDir.walkTopDown()
            .onEnter { dir -> dir.name !in setOf("lib", "build", ".gradle", ".idea", ".kotlin", "node_modules") }
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                val norm = file.invariantSeparatorsPath
                !norm.startsWith("${projectDir.invariantSeparatorsPath}/lib/") &&
                    norm.contains("/src/") &&
                    norm.contains("Main/") &&
                    !norm.contains("/build/")
            }
            .forEach { file ->
                val text = file.readText()
                for (pattern in forbiddenPatterns) {
                    if (text.contains(pattern, ignoreCase = true)) {
                        violations += "${file.relativeTo(projectDir)}: contains forbidden pattern '$pattern'"
                    }
                }
            }
        if (violations.isNotEmpty()) {
            throw GradleException("Forbidden framework fastpath or stub detected in kphp:\n" + violations.joinToString("\n"))
        }
    }
}

val jacocoMergedExcludes = listOf(
    "**/R.class",
    "**/R\$*.class",
    "**/BuildConfig.*",
    "**/Manifest*.*",
    "**/GeneratedKJestMainKt*",
    "**/*Test*.*"
)

tasks.register<JacocoReport>("jestCoverageReportMerged") {
    group = "verification"
    description = "Generates merged JaCoCo XML and CSV coverage reports across all KPHP subprojects."
    executionData.from(provider {
        subprojects.flatMap { sub ->
            val jacocoDir = File(sub.layout.buildDirectory.get().asFile, "jacoco")
            if (!jacocoDir.isDirectory) {
                emptyList()
            } else {
                jacocoDir.listFiles()
                    ?.filter { it.isFile && it.extension == "exec" && it.exists() }
                    .orEmpty()
            }
        }
    })
    classDirectories.from(provider {
        val seenClassRelPaths = HashSet<String>()
        val trees = mutableListOf<Any>()
        for (sub in subprojects) {
            val buildDir = sub.layout.buildDirectory.get().asFile
            val candidateDirs = listOf(
                File(buildDir, "classes/kotlin/jvm/main"),
                File(buildDir, "classes/kotlin/main"),
                File(buildDir, "classes/java/main"),
                File(buildDir, "classes/kotlin/android/main")
            ).filter { it.isDirectory }
            for (dir in candidateDirs) {
                val alreadySeenSnapshot = HashSet(seenClassRelPaths)
                trees.add(
                    sub.fileTree(dir) {
                        include("**/*.class")
                        exclude(jacocoMergedExcludes)
                        if (alreadySeenSnapshot.isNotEmpty()) {
                            exclude { details ->
                                !details.isDirectory &&
                                    details.relativePath.pathString in alreadySeenSnapshot
                            }
                        }
                    }
                )
                dir.walkTopDown()
                    .filter { it.isFile && it.extension == "class" }
                    .forEach { file ->
                        seenClassRelPaths.add(file.relativeTo(dir).invariantSeparatorsPath)
                    }
            }
        }
        trees
    })
    sourceDirectories.from(provider {
        subprojects.flatMap { sub ->
            val srcRoot = sub.file("src")
            if (!srcRoot.isDirectory) {
                emptyList()
            } else {
                srcRoot.listFiles()
                    ?.filter { it.isDirectory && (it.name == "main" || it.name.endsWith("Main")) }
                    ?.flatMap { ssDir ->
                        listOf(File(ssDir, "kotlin"), File(ssDir, "java")).filter { it.isDirectory }
                    }
                    .orEmpty()
            }
        }.distinct()
    })
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jestCoverageReportMerged/jestCoverageReportMerged.xml"))
        csv.required.set(true)
        csv.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jestCoverageReportMerged/jestCoverageReportMerged.csv"))
        html.required.set(false)
    }
    mustRunAfter(provider {
        subprojects.flatMap { sub ->
            val names = buildSet {
                addAll(sub.tasks.withType(JacocoReport::class.java).names)
                addAll(sub.tasks.withType(AbstractTestTask::class.java).names)
                addAll(sub.tasks.withType(com.nexustools.knode.jest.gradle.KJestExecTask::class.java).names)
                addAll(sub.tasks.names.filter { it == "jest" || it.startsWith("jest") })
            }
            names.map { sub.tasks.named(it) }
        }
    })
    onlyIf {
        executionData.files.any { it.exists() && it.length() > 0L }
    }
}

gradle.projectsEvaluated {
    val rootAggregateNames = listOf(
        "jest",
        "jestJvm",
        "jestAndroid",
        "jestWindows",
        "jestWindowsX64",
        "jestLinux",
        "jestLinuxX64",
        "jestLinuxArm64",
        "jestMacos",
        "jestMacosArm64",
        "jestIos",
        "jestIosSimulatorArm64",
        "jestIosArm64",
        "jestCoverageReport",
        "verifyKNodeJestOnlyTests"
    )
    for (taskName in rootAggregateNames) {
        val matchingSubTasks = subprojects.mapNotNull { it.tasks.findByName(taskName) }
        if (matchingSubTasks.isNotEmpty()) {
            val existing = tasks.findByName(taskName)
            val provider = if (existing != null) {
                tasks.named(taskName)
            } else {
                tasks.register(taskName) {
                    group = "verification"
                    description = "Aggregates $taskName across KPHP modules"
                }
            }
            provider.configure {
                dependsOn(matchingSubTasks)
            }
        }
    }
}
