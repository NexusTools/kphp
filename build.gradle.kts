plugins {
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    id("com.nexustools.knode.jest") apply false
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
