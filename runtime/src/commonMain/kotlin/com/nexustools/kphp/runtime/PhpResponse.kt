package com.nexustools.kphp.runtime

/**
 * HTTP response state tracking status code, outgoing headers, `headers_sent`, and cookies.
 */
class PhpResponse(
    var hasServerResponseHandler: Boolean = false
) {
    data class HeaderEntry(val name: String, val value: String)

    var statusCode: Int = 200
    val headers: MutableList<HeaderEntry> = mutableListOf()
    var headersSent: Boolean = false
    var headersSentFile: String = ""
    var headersSentLine: Int = 0

    fun setHeader(name: String, value: String, replace: Boolean = true) {
        ensureNoControlChars("Header name", name)
        ensureNoControlChars("Header value", value)
        if (headersSent) return
        if (replace) {
            headers.removeAll { it.name.equals(name, ignoreCase = true) }
        }
        headers.add(HeaderEntry(name, value))
        if (name.equals("location", ignoreCase = true) && statusCode == 200) {
            statusCode = 302
        }
    }

    fun removeHeader(name: String? = null) {
        if (headersSent) return
        if (name == null) {
            headers.clear()
            return
        }
        headers.removeAll { it.name.equals(name, ignoreCase = true) }
    }

    fun getHeader(name: String): String? =
        headers.lastOrNull { it.name.equals(name, ignoreCase = true) }?.value

    fun getHeadersList(): List<String> = headers.map { "${it.name}: ${it.value}" }

    fun markHeadersSent(file: String = "", line: Int = 0) {
        if (!headersSent) {
            headersSent = true
            headersSentFile = file
            headersSentLine = line
        }
    }

    fun setCookie(
        name: String,
        value: String = "",
        expires: Long = 0L,
        path: String = "",
        domain: String = "",
        secure: Boolean = false,
        httponly: Boolean = false,
        raw: Boolean = false,
        samesite: String = ""
    ) {
        ensureNoControlChars("Cookie name", name)
        ensureNoControlChars("Cookie value", value)
        ensureNoControlChars("Cookie path", path)
        ensureNoControlChars("Cookie domain", domain)
        ensureNoControlChars("Cookie samesite", samesite)
        if (headersSent) return
        val encodedName = if (raw) name else encodeUrlComponent(name)
        val encodedValue = if (raw) value else encodeUrlComponent(value)
        val sb = StringBuilder()
        sb.append(encodedName).append('=').append(encodedValue)
        if (expires > 0L) {
            sb.append("; expires=").append(formatHttpDate(expires))
        }
        if (path.isNotEmpty()) sb.append("; path=").append(path)
        if (domain.isNotEmpty()) sb.append("; domain=").append(domain)
        if (secure) sb.append("; secure")
        if (httponly) sb.append("; HttpOnly")
        if (samesite.isNotEmpty()) sb.append("; SameSite=").append(samesite)
        setHeader("Set-Cookie", sb.toString(), replace = false)
    }

    companion object {
        private fun ensureNoControlChars(field: String, value: String) {
            for (i in 0 until value.length) {
                val ch = value[i]
                if (ch == '\r' || ch == '\n' || ch == '\u0000') {
                    throw PhpValueError("$field may not contain CR, LF, or NUL bytes")
                }
            }
        }

        private const val HEX = "0123456789ABCDEF"
        private val DAYS = arrayOf("Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed")
        private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

        internal fun encodeUrlComponent(input: String): String {
            val bytes = input.encodeToByteArray()
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val ch = c.toChar()
                if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                    sb.append(ch)
                } else {
                    sb.append('%')
                    sb.append(HEX[c ushr 4])
                    sb.append(HEX[c and 0x0F])
                }
            }
            return sb.toString()
        }

        internal fun formatHttpDate(epochSeconds: Long): String {
            var daysSinceEpoch = floorDiv(epochSeconds, 86400L)
            var secOfDay = (epochSeconds - daysSinceEpoch * 86400L).toInt()
            val dow = ((daysSinceEpoch % 7) + 7) % 7
            val hour = secOfDay / 3600
            secOfDay %= 3600
            val minute = secOfDay / 60
            val second = secOfDay % 60

            // Howard Hinnant civil-from-days algorithm
            val z = daysSinceEpoch + 719468L
            val era = if (z >= 0) z / 146097L else (z - 146096L) / 146097L
            val doe = z - era * 146097L
            val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L
            val y = yoe + era * 400L
            val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
            val mp = (5L * doy + 2L) / 153L
            val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
            val m = (mp + (if (mp < 10L) 3L else -9L)).toInt()
            val year = (y + if (m <= 2) 1L else 0L).toInt()

            return "${DAYS[dow.toInt()]}, ${pad2(d)} ${MONTHS[m - 1]} ${pad4(year)} ${pad2(hour)}:${pad2(minute)}:${pad2(second)} GMT"
        }

        private fun floorDiv(a: Long, b: Long): Long {
            val q = a / b
            return if ((a xor b) < 0 && q * b != a) q - 1 else q
        }

        private fun pad2(v: Int): String = if (v < 10) "0$v" else v.toString()
        private fun pad4(v: Int): String = v.toString().padStart(4, '0')
    }
}
