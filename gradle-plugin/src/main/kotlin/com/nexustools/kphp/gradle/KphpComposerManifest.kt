package com.nexustools.kphp.gradle

import com.nexustools.kphp.optimizer.PhpCompileTimeJson
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import java.io.File

/**
 * Parsed `composer.json` package metadata describing PSR-4 autoload namespaces, autoloaded helper
 * files, binaries, and library root discovery for [KphpComposerFrontendProvider].
 */
data class KphpComposerManifest(
    val packageName: String,
    val description: String = "",
    val psr4: Map<String, List<String>> = emptyMap(),
    val autoloadFiles: List<String> = emptyList(),
    val classmapDirs: List<String> = emptyList(),
    val binFiles: List<String> = emptyList()
) {
    fun deriveModuleStem(): String {
        val raw = packageName.substringAfterLast('/').ifBlank { packageName }
        val parts = raw.split('-', '_', '.', '/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return "PhpComposerLib"
        return parts.joinToString("") { p ->
            p.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }.replace(Regex("[^A-Za-z0-9_]"), "").ifEmpty { "PhpComposerLib" }
    }

    fun resolvePsr4File(rootDir: File, className: String): File? {
        val cleanClass = className.trimStart('\\')
        if (cleanClass.isEmpty()) return null
        val sortedPrefixes = psr4.entries.sortedByDescending { it.key.length }
        for ((prefix, dirs) in sortedPrefixes) {
            val normPrefix = prefix.trimStart('\\')
            if (normPrefix.isEmpty() || cleanClass.startsWith(normPrefix, ignoreCase = false)) {
                val relClass = cleanClass.removePrefix(normPrefix).replace('\\', '/')
                for (dir in dirs) {
                    val candidate = File(File(rootDir, dir), "$relClass.php")
                    if (candidate.isFile) return candidate
                }
            }
        }
        return null
    }

    companion object {
        fun parse(rootDir: File): KphpComposerManifest {
            val manifestFile = File(rootDir, "composer.json")
            if (!manifestFile.isFile) {
                return KphpComposerManifest(
                    packageName = rootDir.name.ifBlank { "composer-library" },
                    psr4 = mapOf("" to listOf("src/"))
                )
            }
            val parsed = PhpCompileTimeJson.decodeAssociative(manifestFile.readText(Charsets.UTF_8)) as? PhpCompileTimeValue.ArrayVal
                ?: return KphpComposerManifest(packageName = rootDir.name.ifBlank { "composer-library" })

            val pkgName = strField(parsed, "name") ?: rootDir.name.ifBlank { "composer-library" }
            val desc = strField(parsed, "description") ?: ""
            val psr4Out = LinkedHashMap<String, List<String>>()
            val autoloadFiles = mutableListOf<String>()
            val classmapDirs = mutableListOf<String>()

            val autoloadObj = objField(parsed, "autoload")
            if (autoloadObj != null) {
                val psr4Obj = objField(autoloadObj, "psr-4")
                if (psr4Obj != null) {
                    for ((k, v) in psr4Obj.entries) {
                        val nsKey = (k as? PhpCompileTimeValue.StrKey)?.value ?: continue
                        val dirList = when (v) {
                            is PhpCompileTimeValue.StrVal -> listOf(v.value)
                            is PhpCompileTimeValue.ArrayVal -> v.entries.values.mapNotNull { (it as? PhpCompileTimeValue.StrVal)?.value }
                            else -> emptyList()
                        }
                        if (dirList.isNotEmpty()) psr4Out[nsKey] = dirList
                    }
                }
                val filesArr = objField(autoloadObj, "files")
                if (filesArr != null) {
                    for (elem in filesArr.entries.values) {
                        (elem as? PhpCompileTimeValue.StrVal)?.value?.let { autoloadFiles.add(it) }
                    }
                }
                val cmArr = objField(autoloadObj, "classmap")
                if (cmArr != null) {
                    for (elem in cmArr.entries.values) {
                        (elem as? PhpCompileTimeValue.StrVal)?.value?.let { classmapDirs.add(it) }
                    }
                }
            }

            val binList = mutableListOf<String>()
            val binVal = getEntry(parsed, "bin")
            when (binVal) {
                is PhpCompileTimeValue.StrVal -> binList.add(binVal.value)
                is PhpCompileTimeValue.ArrayVal -> {
                    for (elem in binVal.entries.values) {
                        (elem as? PhpCompileTimeValue.StrVal)?.value?.let { binList.add(it) }
                    }
                }
                else -> Unit
            }

            return KphpComposerManifest(
                packageName = pkgName,
                description = desc,
                psr4 = psr4Out,
                autoloadFiles = autoloadFiles,
                classmapDirs = classmapDirs,
                binFiles = binList
            )
        }

        private fun getEntry(arr: PhpCompileTimeValue.ArrayVal, key: String): PhpCompileTimeValue? =
            arr.entries[PhpCompileTimeValue.StrKey(key)]

        private fun strField(arr: PhpCompileTimeValue.ArrayVal, key: String): String? =
            (getEntry(arr, key) as? PhpCompileTimeValue.StrVal)?.value

        private fun objField(arr: PhpCompileTimeValue.ArrayVal, key: String): PhpCompileTimeValue.ArrayVal? =
            getEntry(arr, key) as? PhpCompileTimeValue.ArrayVal
    }
}
