package com.nexustools.kphp.runtime

/**
 * Mutable per-request PHP INI configuration registry backing `ini_get`, `ini_set`, `ini_restore`, and `ini_get_all`.
 * Shares immutable base defaults globally and allocates per-request override maps lazily.
 */
class PhpIniSettings(
    initialOverrides: Map<String, String> = emptyMap()
) {
    private var customDefaults: LinkedHashMap<String, String>? = null
    private var overrides: LinkedHashMap<String, String>? = null

    init {
        if (initialOverrides.isNotEmpty()) {
            val ov = LinkedHashMap<String, String>(initialOverrides.size)
            for ((k, v) in initialOverrides) {
                val norm = PhpIdentifiers.toLowercaseAsciiIfNeeded(k)
                if (!BASE_DEFAULTS.containsKey(norm)) {
                    val cd = customDefaults ?: LinkedHashMap<String, String>(4).also { customDefaults = it }
                    if (!cd.containsKey(norm)) cd[norm] = v
                }
                ov[norm] = v
            }
            overrides = ov
        }
    }

    fun getCanonical(canonicalOption: String): String? =
        overrides?.get(canonicalOption)
            ?: customDefaults?.get(canonicalOption)
            ?: BASE_DEFAULTS[canonicalOption]

    fun get(option: String): String? =
        getCanonical(PhpIdentifiers.toLowercaseAsciiIfNeeded(option))

    fun setCanonical(canonicalOption: String, value: String): String? {
        val previous = getCanonical(canonicalOption)
        if (!BASE_DEFAULTS.containsKey(canonicalOption)) {
            val cd = customDefaults ?: LinkedHashMap<String, String>(4).also { customDefaults = it }
            if (!cd.containsKey(canonicalOption)) {
                cd[canonicalOption] = ""
            }
        }
        val ov = overrides ?: LinkedHashMap<String, String>(4).also { overrides = it }
        ov[canonicalOption] = value
        return previous
    }

    fun set(option: String, value: String): String? =
        setCanonical(PhpIdentifiers.toLowercaseAsciiIfNeeded(option), value)

    fun restoreCanonical(canonicalOption: String): Boolean {
        if (BASE_DEFAULTS.containsKey(canonicalOption)) {
            overrides?.remove(canonicalOption)
            return true
        }
        val cd = customDefaults?.get(canonicalOption) ?: return false
        val ov = overrides ?: LinkedHashMap<String, String>(4).also { overrides = it }
        ov[canonicalOption] = cd
        return true
    }

    fun restore(option: String): Boolean =
        restoreCanonical(PhpIdentifiers.toLowercaseAsciiIfNeeded(option))

    fun snapshot(): Map<String, String> {
        val out = LinkedHashMap<String, String>(BASE_DEFAULTS.size + (customDefaults?.size ?: 0))
        out.putAll(BASE_DEFAULTS)
        customDefaults?.let { out.putAll(it) }
        overrides?.let { out.putAll(it) }
        return out
    }

    fun getDefaultCanonical(canonicalOption: String): String? =
        BASE_DEFAULTS[canonicalOption] ?: customDefaults?.get(canonicalOption)

    fun getDefault(option: String): String? =
        getDefaultCanonical(PhpIdentifiers.toLowercaseAsciiIfNeeded(option))

    companion object {
        val BASE_DEFAULTS: Map<String, String> = linkedMapOf(
            "display_errors" to "1",
            "display_startup_errors" to "1",
            "error_reporting" to PhpError.E_ALL.toString(),
            "log_errors" to "1",
            "error_log" to "",
            "memory_limit" to "512M",
            "max_execution_time" to "30",
            "max_input_time" to "60",
            "max_input_vars" to "1000",
            "post_max_size" to "64M",
            "upload_max_filesize" to "64M",
            "file_uploads" to "1",
            "date.timezone" to "UTC",
            "default_charset" to "UTF-8",
            "default_mimetype" to "text/html",
            "include_path" to ".",
            "output_buffering" to "4096",
            "implicit_flush" to "0",
            "html_errors" to "1",
            "precision" to "14",
            "serialize_precision" to "-1",
            "short_open_tag" to "1",
            "zend.assertions" to "1",
            "assert.active" to "1",
            "allow_url_fopen" to "1",
            "unserialize_max_depth" to "4096",
            "open_basedir" to ""
        )
    }
}
