package com.nexustools.kphp.optimizer

/**
 * Abstraction for loading PHP source text by normalized file path during Stage 2 whole-program optimization.
 */
fun interface PhpFileLoader {
    fun load(path: String): String?

    companion object {
        fun inMemory(files: Map<String, String>): PhpFileLoader {
            val normalized = files.entries.associate { (k, v) -> canonicalizePath(k) to v }
            return PhpFileLoader { path ->
                normalized[canonicalizePath(path)] ?: files[path]
            }
        }

        fun canonicalizePath(rawPath: String): String {
            val slashPath = rawPath.replace('\\', '/')
            val isAbsoluteUnix = slashPath.startsWith("/")
            val drivePrefix = if (slashPath.length >= 2 && slashPath[1] == ':' && slashPath[0].isLetter()) {
                slashPath.substring(0, 2)
            } else {
                ""
            }
            val body = if (drivePrefix.isNotEmpty()) slashPath.substring(2) else slashPath
            val isAbsWithDrive = drivePrefix.isNotEmpty() && body.startsWith("/")
            val parts = body.split('/')
            val stack = mutableListOf<String>()
            for (part in parts) {
                when (part) {
                    "", "." -> Unit
                    ".." -> {
                        if (stack.isNotEmpty() && stack.last() != "..") {
                            stack.removeAt(stack.lastIndex)
                        } else if (!isAbsoluteUnix && !isAbsWithDrive) {
                            stack.add("..")
                        }
                    }
                    else -> stack.add(part)
                }
            }
            val joined = stack.joinToString("/")
            return when {
                drivePrefix.isNotEmpty() && isAbsWithDrive -> "$drivePrefix/$joined"
                drivePrefix.isNotEmpty() -> "$drivePrefix$joined"
                isAbsoluteUnix -> "/$joined"
                joined.isEmpty() -> "."
                else -> joined
            }
        }

        fun resolveRelativePath(fromFile: String, target: String): String {
            val normTarget = target.replace('\\', '/')
            if (normTarget.startsWith("/") || (normTarget.length >= 2 && normTarget[1] == ':' && normTarget[0].isLetter())) {
                return canonicalizePath(normTarget)
            }
            val normFrom = canonicalizePath(fromFile)
            val dir = PhpBuiltinOptFuns.phpDirname(normFrom)
            val combined = if (dir == "." || dir.isEmpty()) normTarget else "$dir/$normTarget"
            return canonicalizePath(combined)
        }
    }
}
